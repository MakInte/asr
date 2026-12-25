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


_DIGIT = {w: str(i) for i, w in enumerate("zero one two three four five six seven eight nine".split())}
_TEEN = {w: 10 + i for i, w in enumerate("ten eleven twelve thirteen fourteen fifteen sixteen seventeen "
                                         "eighteen nineteen".split())}
_TENS = {w: 10 * i for i, w in enumerate("twenty thirty forty fifty sixty seventy eighty ninety".split(), start=2)}


def written(text: str) -> list[str]:
    """`words(text)` in written form, so engines that write "P-1001", "TX-404" or "30" are scored against
    a spoken-form reference ("p one zero zero one", "t x four oh four", "thirty") on what they heard, not
    on how they format it (T7.4). Runs of number words become one number: digits said one by one join
    ("four oh two" → 402), tens take a following unit ("thirty five" → 35); single letters spelled out
    join ("t x" → tx); a letter run and the number after it join ("p 1001" → p1001); adjacent digit
    groups join ("1,001" → 1001). Not a general number parser: hundreds and thousands are left as said."""
    out: list[str] = []
    ws = words(text)
    i = 0
    while i < len(ws):
        w = ws[i]
        if w in _TENS:
            n = _TENS[w]
            if i + 1 < len(ws) and ws[i + 1] in _DIGIT and ws[i + 1] != "zero":
                n, i = n + int(_DIGIT[ws[i + 1]]), i + 1
            out.append(str(n))
        elif w in _TEEN:
            out.append(str(_TEEN[w]))
        elif w in _DIGIT or (w == "oh" and out and out[-1].isdigit() and i + 1 < len(ws) and ws[i + 1] in _DIGIT):
            digit = _DIGIT.get(w, "0")
            out.append(out.pop() + digit if out and out[-1].isdigit() and i and (ws[i - 1] in _DIGIT
                                                                                   or ws[i - 1] == "oh") else digit)
        elif w.isdigit() and out and out[-1].isdigit() and i and ws[i - 1].isdigit():
            out.append(out.pop() + w)
        elif len(w) == 1 and w.isalpha() and w not in ("a", "i") and out and out[-1].isalpha() and i and \
                len(ws[i - 1]) == 1 and ws[i - 1] not in ("a", "i"):
            out.append(out.pop() + w)
        else:
            out.append(w)
        i += 1
    joined: list[str] = []
    for w in out:   # a spelled-out letter run, then its number: one id
        if w.isdigit() and joined and joined[-1].isalpha() and len(joined[-1]) <= 3 and joined[-1] not in STOP \
                and joined[-1] not in _LETTER_WORDS:
            joined.append(joined.pop() + w)
        else:
            joined.append(w)
    return joined


#: Short words that are words, not spelled-out letters, before a number ("pole p 1001" joins, "add 3" doesn't)
_LETTER_WORDS = frozenset("add all any are can did get got had has its let may new not now off old one our out put "
                          "saw see set six ten two use was way yes".split())


def wer_written(reference: str, hypothesis: str) -> tuple[int, int]:
    """`wer` over `written` forms: what the engine heard, whatever its number formatting."""
    ref = written(reference)
    return sum(op != "ok" for op, *_ in align(ref, written(hypothesis))), len(ref)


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
