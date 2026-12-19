"""The accuracy loop (plan 2.4): word error rate from transcript/correction pairs, the weekly report, and
the boost list the corrections feed.

* `wer(reference, hypothesis)`: word-level edit distance over normalized words (lower case, no punctuation,
  hyphens split), as (errors, reference words).
* `misses(reference, hypothesis)`: the reference words the engine substituted or dropped: what it keeps
  getting wrong, and so what phrase boosting should favour.
* `build_reports(conn, org, start, end)`: one `accuracy_report` per engine over the corrections made in
  the period; `refresh_boost(conn, org)`: the `correction` terms of `boost_term`, rebuilt from the last
  90 days (an admin's `manual` terms are kept).
"""

from __future__ import annotations

import re
from collections import Counter
from datetime import datetime, timedelta
from typing import Any

from psycopg.types.json import Jsonb

BOOST_WINDOW = timedelta(days=90)
BOOST_MIN_COUNT = 2           # a word missed once is noise; twice is a pattern
BOOST_MAX_TERMS = 200
STOP = frozenset("""a an and are as at be but by for from had has have he her his i in is it its me my of on or our
she so that the their them then there they this to up us was we were what when where which who will with you your
uh um oh okay ok yeah""".split())
NUMBER_WORDS = frozenset("""zero one two three four five six seven eight nine ten eleven twelve thirteen fourteen
fifteen sixteen seventeen eighteen nineteen twenty thirty forty fifty sixty seventy eighty ninety hundred
thousand""".split())


_SAME = {"o": "oh", "okay": "ok"}   # spellings that are the same word said


def words(text: str) -> list[str]:
    return [_SAME.get(w, w) for w in re.findall(r"[a-z0-9']+", text.lower().replace("-", " "))]


def align(ref: list[str], hyp: list[str]) -> list[tuple[str, str | None, str | None]]:
    """The edit operations turning `hyp` into `ref`: ("ok"|"sub"|"del"|"ins", ref word, hyp word)."""
    n, m = len(ref), len(hyp)
    d = [[0] * (m + 1) for _ in range(n + 1)]
    for i in range(n + 1):
        d[i][0] = i
    for j in range(m + 1):
        d[0][j] = j
    for i in range(1, n + 1):
        for j in range(1, m + 1):
            d[i][j] = min(d[i - 1][j] + 1, d[i][j - 1] + 1, d[i - 1][j - 1] + (ref[i - 1] != hyp[j - 1]))
    ops = []
    i, j = n, m
    while i or j:
        if i and j and d[i][j] == d[i - 1][j - 1] + (ref[i - 1] != hyp[j - 1]):
            ops.append(("ok" if ref[i - 1] == hyp[j - 1] else "sub", ref[i - 1], hyp[j - 1]))
            i, j = i - 1, j - 1
        elif i and d[i][j] == d[i - 1][j] + 1:
            ops.append(("del", ref[i - 1], None))
            i -= 1
        else:
            ops.append(("ins", None, hyp[j - 1]))
            j -= 1
    return ops[::-1]


def wer(reference: str, hypothesis: str) -> tuple[int, int]:
    ref = words(reference)
    return sum(op != "ok" for op, *_ in align(ref, words(hypothesis))), len(ref)


def misses(reference: str, hypothesis: str) -> Counter:
    """Content words of the reference the engine got wrong (numbers and filler aren't boost material)."""
    out: Counter = Counter()
    for op, r, _ in align(words(reference), words(hypothesis)):
        if op in ("sub", "del") and r and r not in STOP and r not in NUMBER_WORDS and not r.isdigit() and len(r) > 2:
            out[r] += 1
    return out


async def build_reports(conn, org_id, start: datetime, end: datetime) -> list[dict[str, Any]]:
    rows = await (await conn.execute(
        """SELECT engine, machine, corrected FROM app.transcript_correction
           WHERE org_id = %s AND updated_at >= %s AND updated_at < %s ORDER BY engine""",
        (org_id, start, end))).fetchall()
    by_engine: dict[str, list] = {}
    for r in rows:
        by_engine.setdefault(r["engine"], []).append(r)
    out = []
    for engine, pairs in by_engine.items():
        errors = ref = 0
        missed: Counter = Counter()
        for p in pairs:
            e, n = wer(p["corrected"], p["machine"])
            errors, ref = errors + e, ref + n
            missed += misses(p["corrected"], p["machine"])
        top = [{"word": w, "count": c} for w, c in missed.most_common(20)]
        row = await (await conn.execute(
            """INSERT INTO app.accuracy_report (org_id, period_start, period_end, engine, sessions, ref_words, errors,
                                                wer, top_misses)
               VALUES (%s, %s, %s, %s, %s, %s, %s, %s, %s)
               ON CONFLICT (org_id, period_start, engine) DO UPDATE SET period_end = EXCLUDED.period_end,
                   sessions = EXCLUDED.sessions, ref_words = EXCLUDED.ref_words, errors = EXCLUDED.errors,
                   wer = EXCLUDED.wer, top_misses = EXCLUDED.top_misses, created_at = now()
               RETURNING *""",
            (org_id, start, end, engine, len(pairs), ref, errors, errors / ref if ref else None, Jsonb(top)))).fetchone()
        out.append(view(row))
    return out


async def refresh_boost(conn, org_id, now: datetime) -> list[str]:
    """Rebuilds the org's `correction` boost terms; returns them, most missed first."""
    rows = await (await conn.execute(
        "SELECT machine, corrected FROM app.transcript_correction WHERE org_id = %s AND updated_at >= %s",
        (org_id, now - BOOST_WINDOW))).fetchall()
    missed: Counter = Counter()
    for r in rows:
        missed += misses(r["corrected"], r["machine"])
    terms = [(w, c) for w, c in missed.most_common(BOOST_MAX_TERMS) if c >= BOOST_MIN_COUNT]
    await conn.execute("DELETE FROM app.boost_term WHERE org_id = %s AND source = 'correction' AND NOT term = ANY (%s)",
                       (org_id, [w for w, _ in terms]))
    for w, c in terms:
        await conn.execute(
            """INSERT INTO app.boost_term (org_id, term, weight, source) VALUES (%s, %s, %s, 'correction')
               ON CONFLICT (org_id, term) DO UPDATE SET weight = EXCLUDED.weight, updated_at = now()
               WHERE app.boost_term.source = 'correction'""", (org_id, w, c))
    return [w for w, _ in terms]


def view(row: dict[str, Any]) -> dict[str, Any]:
    return {"id": row["id"], "period_from": row["period_start"].isoformat(), "period_until": row["period_end"].isoformat(),
            "engine": row["engine"], "sessions": row["sessions"], "ref_words": row["ref_words"], "errors": row["errors"],
            "wer": row["wer"], "top_misses": row["top_misses"], "created_at": row["created_at"].isoformat()}
