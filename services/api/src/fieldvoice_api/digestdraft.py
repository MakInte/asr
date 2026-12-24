"""AI wording of the storm digest (situation.py): a short draft for a handover or a call.

Optional, per org (`digest_ai_draft`, off by default). The model gets only the digest's own lines, as the person
who asked sees them, and says them in a few sentences; each names the lines it came from. A sentence is dropped
unless every number, id and name in it is in those lines (`wrong`): the rules digest stays the record, and the
draft is labeled as one, with its time.

It never runs by itself, and reports come first:

* `POST /digest/draft` asks for one. While what the digest counts is the same (`signature`) and the draft is
  under `FRESH` old, the one there is given again, even to someone else who sees exactly the same lines.
* The job waits in the `extract` queue behind everything else (`PRIORITY`), and puts itself off while any report
  is being transcribed or extracted. After `GIVE_UP` it stops trying. So a report waits for at most the one
  draft already being written (evals/digest: about 2 s).

`app.digest_draft` holds one row for each person: their latest. Retention deletes it after `KEEP_DAYS`.
"""

from __future__ import annotations

import asyncio
import hashlib
import json
import logging
import re
import urllib.request
from datetime import datetime, timedelta, timezone
from typing import Annotated, Any
from uuid import UUID

from fastapi import APIRouter, Depends, Query, Request

from . import config, jobqueue, situation
from .access import permit
from .db import Principal
from .pipeline.schema_subset import validate
from .problems import ApiError

log = logging.getLogger(__name__)
router = APIRouter(tags=["triage"])

FRESH, GIVE_UP, RETRY = timedelta(minutes=60), timedelta(minutes=15), timedelta(seconds=10)
PRIORITY, KEEP_DAYS = -10, 7

SENTENCES, SENTENCE_MAX = 6, 280

PROMPT = f"""You word a storm digest for a utility control room. You get numbered facts. Write a short summary that a
supervisor can read aloud at a shift change: 2 to {SENTENCES} plain sentences, the most urgent first.

- Use only the facts. Copy every number, unit, id and name exactly as written, in digits. Never add, subtract or
  round numbers, and never turn one into words, a share or a trend.
- Every fact marked "attention" must be covered. Leave out what matters least.
- Say what is so. No advice, no causes, no guesses, no greeting, no praise.
- A time window ("in the last 12 h") belongs only to the facts that have it. Never put them in one sentence with others.
- One sentence for each attention fact, close to its own words.
- For each sentence, list in `facts` the numbers of every fact it uses.
Answer with JSON only."""

_NUMBER = re.compile(r"\d+(?:\.\d+)?")
#: A number with what it counts: "2 critical", "41 min", "5 crews". Two numbers of a line that changed places must not pass.
_PAIR = re.compile(r"(\d+) (critical|high|medium|low|info)\b")
_SPAN = re.compile(r"\d+ h(?: \d+ min)?\b|\d+ min\b|\d+ days\b")
_COUNT = re.compile(r"(\d+) (?:(?!of |have |has |are |is |with |no |and |on |in )[a-z]+ ){0,4}?"
                    r"(fault|crew|order|time|report|repair|roadblock|alert|group)s?\b")
_WORDS = {w: n for n, w in enumerate(("one two three four five six seven eight nine ten eleven twelve thirteen fourteen "
                                      "fifteen sixteen seventeen eighteen nineteen").split(), 1)}
_WORDS |= {w: n * 10 for n, w in enumerate("twenty thirty forty fifty sixty seventy eighty ninety".split(), 2)}
_WORD = re.compile(r"\b(?:(" + "|".join(w for w, n in _WORDS.items() if n >= 20) + r")[- ])?(" + "|".join(_WORDS) + r")\b",
                   re.IGNORECASE)
#: The digest's window. A sentence that has it may only use lines that have it: "3 crews are out in the last 12 h" is false.
_WINDOW = re.compile(r"\blast \d+ h")
#: Words that claim what a count can't: a share, a trend, a cause, advice.
_CLAIM = re.compile(r"\b(most|majority|half|several|increas\w*|decreas\w*|rising|falling|worse\w*|improv\w*|"
                    r"because|caused|due to|should|must|recommend\w*|need(?:s|ed)? to)\b", re.IGNORECASE)
_NAME = re.compile(r"[A-Z0-9][\w'/&-]*")


def schema(n: int) -> dict[str, Any]:
    """The answer's schema for [n] facts, in what llama.cpp enforces (schema_subset.py)."""
    return {"type": "object", "additionalProperties": False, "required": ["sentences"], "properties": {
        "sentences": {"type": "array", "minItems": 1, "maxItems": SENTENCES, "items": {
            "type": "object", "additionalProperties": False, "required": ["facts", "text"], "properties": {
                "facts": {"type": "array", "minItems": 1, "maxItems": 8,
                          "items": {"type": "integer", "minimum": 1, "maximum": max(1, n)}},
                "text": {"type": "string", "minLength": 1, "maxLength": SENTENCE_MAX}}}}}}


def facts(lines: list[dict]) -> str:
    return "\n".join(f"{i}. [{ln['section']}] {ln['text']}" for i, ln in enumerate(lines, 1))


def wrong(text: str, cited: list[str]) -> str | None:
    """Why [text] says something its cited lines don't; None when it doesn't."""
    source = " ".join(cited)
    digits = _WORD.sub(lambda m: str(sum(_WORDS[w.lower()] for w in m.groups() if w)), text)
    if extra := set(_NUMBER.findall(digits)) - set(_NUMBER.findall(source)):
        return f"number {min(extra)}"
    for figure in (_SPAN, _PAIR, _COUNT):
        if extra := set(figure.findall(digits)) - set(figure.findall(source)):
            one = min(extra)
            return f"figure {one if isinstance(one, str) else ' '.join(one)}"
    if _WINDOW.search(digits) and not all(_WINDOW.search(c) for c in cited):
        return "window"
    lower = source.lower()
    if m := next((m for m in _CLAIM.finditer(text) if m[0].lower() not in lower), None):
        return f"claim {m[0].lower()}"
    known = {w.lower() for w in re.findall(r"[\w'/&-]+", source)}
    for m in _NAME.finditer(text):
        if m.start() and text[m.start() - 2:m.start()] != ". " and not m[0].isdigit() and m[0].lower() not in known:
            return f"name {m[0]}"
    return None


def check(answer: Any, lines: list[dict]) -> tuple[list[dict[str, Any]], list[str]]:
    """The sentences that hold, as `{text, lines: [key]}`, and why the others were dropped."""
    if problems := validate(schema(len(lines)), answer):
        return [], [f"schema: {problems[0]}"]
    good, dropped = [], []
    for s in answer["sentences"]:
        text, cited = " ".join(s["text"].split()), [lines[i - 1] for i in dict.fromkeys(s["facts"])]
        if why := wrong(text, [ln["text"] for ln in cited]):
            dropped.append(f"{why}: {text}")
        else:
            good.append({"text": text, "lines": [ln["key"] for ln in cited]})
    return good, dropped


def complete(good: list[dict[str, Any]], lines: list[dict]) -> list[dict[str, Any]]:
    """[good] with the rules' own words for each attention line no sentence kept: a draft never hides one."""
    said = {k for s in good for k in s["lines"]}
    return good and good + [{"text": ln["text"], "lines": [ln["key"]]} for ln in lines
                            if ln["section"] == "attention" and ln["key"] not in said]


class WriterUnavailable(Exception):
    """The model didn't answer, or answered something unusable."""


class LlmWriter:
    """One call to the local chat model (the extraction model's endpoint)."""

    def __init__(self, url: str, model: str, timeout_s: float = 60.0) -> None:
        self.url = url.rstrip("/") + "/chat/completions"
        self.model, self.timeout_s = model, timeout_s

    def _call(self, lines: list[dict]) -> Any:
        body = {"model": self.model, "temperature": 0, "max_tokens": 700,
                "messages": [{"role": "system", "content": PROMPT}, {"role": "user", "content": facts(lines)}],
                "response_format": {"type": "json_schema", "json_schema": {"name": "digest", "schema": schema(len(lines))}},
                "chat_template_kwargs": {"enable_thinking": False}}
        req = urllib.request.Request(self.url, data=json.dumps(body).encode(), method="POST",
                                     headers={"Content-Type": "application/json"})
        try:
            with urllib.request.urlopen(req, timeout=self.timeout_s) as r:  # noqa: S310 (local URL only)
                return json.loads(json.load(r)["choices"][0]["message"]["content"])
        except (OSError, KeyError, IndexError, TypeError, ValueError) as e:
            raise WriterUnavailable(f"the model didn't answer: {e}") from e

    async def write(self, lines: list[dict]) -> tuple[list[dict[str, Any]], list[str]]:
        good, dropped = check(await asyncio.to_thread(self._call, lines), lines)
        return complete(good, lines), dropped


# ---- asking for one -------------------------------------------------------------------------------------


def signature(d: dict[str, Any]) -> str:
    """What the digest says, without the times that pass by themselves: equal means nothing changed."""
    said = [[ln["key"], _SPAN.sub("", ln["text"]), ln["count"], ln["refs"], ln["more"]] for ln in d["lines"]]
    return hashlib.sha256(json.dumps([d["storm_event_id"], d["territory_id"], d["hours"], said]).encode()).hexdigest()


async def wanted(conn, org_id: Any) -> bool:
    return bool(config.merge(await config.layers_for(conn, org_id)).settings["digest_ai_draft"])


MINE_SQL = "SELECT * FROM app.digest_draft WHERE org_id = %s AND user_id = %s"
SAME_SQL = """SELECT as_of, sentences, model FROM app.digest_draft
              WHERE org_id = %s AND signature = %s AND state = 'ready' AND as_of > %s ORDER BY as_of DESC LIMIT 1"""
PUT_SQL = """
INSERT INTO app.digest_draft (org_id, user_id, storm_event_id, territory_id, hours, signature, state, as_of, lines, sentences, model)
VALUES (%(org)s, %(user)s, %(storm)s, %(ter)s, %(hours)s, %(sig)s, %(state)s, %(as_of)s, %(lines)s::jsonb, %(sentences)s::jsonb, %(model)s)
ON CONFLICT (org_id, user_id) DO UPDATE SET storm_event_id = EXCLUDED.storm_event_id, territory_id = EXCLUDED.territory_id,
  hours = EXCLUDED.hours, signature = EXCLUDED.signature, state = EXCLUDED.state, reason = NULL, as_of = EXCLUDED.as_of,
  lines = EXCLUDED.lines, sentences = EXCLUDED.sentences, model = EXCLUDED.model, requested_at = now()
RETURNING *"""


def view(row: dict | None, d: dict[str, Any], on: bool) -> dict[str, Any]:
    """[row] as the answer for the digest [d]; one asked for with other filters is not shown."""
    if row and (row["storm_event_id"], row["territory_id"], row["hours"]) != (d["storm_event_id"], d["territory_id"], d["hours"]):
        row = None
    state = "off" if not on else row["state"] if row else "none"
    ready = state == "ready"
    return {"state": state, "reason": row["reason"] if state == "failed" else None,
            "as_of": row["as_of"].isoformat() if ready else None, "model": row["model"] if ready else None,
            "sentences": row["sentences"] if ready else [],
            "current": ready and row["signature"] == signature(d) and d["as_of"] - row["as_of"] < FRESH}


Storm = Annotated[str | None, Query(pattern=r"^stm_[0-9a-f]{32}$")]
Territory = Annotated[str | None, Query(pattern=r"^ter_[0-9a-f]{32}$")]
Hours = Annotated[int, Query(ge=1, le=72)]


@router.get("/digest/draft", operation_id="getDigestDraft")
async def get_draft(request: Request, p: Principal = Depends(permit("triage.read")), storm_event_id: Storm = None,
                    territory_id: Territory = None, hours: Hours = 12) -> dict[str, Any]:
    """The caller's latest draft for these filters, and whether the digest still says the same."""
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        d = await situation.gather(conn, p.org_id, storm_event_id, territory_id, hours)
        row = await (await conn.execute(MINE_SQL, (p.org_id, p.user_id))).fetchone()
        return view(row, d, await wanted(conn, p.org_id))


@router.post("/digest/draft", operation_id="askDigestDraft")
async def ask_draft(request: Request, p: Principal = Depends(permit("triage.read")), storm_event_id: Storm = None,
                    territory_id: Territory = None, hours: Hours = 12) -> dict[str, Any]:
    """Asks for a draft of the digest as it is now; the one there is, when nothing changed."""
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        if not await wanted(conn, p.org_id):
            raise ApiError(409, "digest_draft_off", "the organization has not turned on AI drafts of the digest")
        d = await situation.gather(conn, p.org_id, storm_event_id, territory_id, hours)
        row, sig = await (await conn.execute(MINE_SQL, (p.org_id, p.user_id))).fetchone(), signature(d)
        now = view(row, d, True)
        if now["current"] or (now["state"] == "waiting" and row["signature"] == sig and d["as_of"] - row["requested_at"] < GIVE_UP):
            return now
        same = await (await conn.execute(SAME_SQL, (p.org_id, sig, d["as_of"] - FRESH))).fetchone()
        row = await (await conn.execute(PUT_SQL, {
            "org": p.org_id, "user": p.user_id, "storm": storm_event_id, "ter": territory_id, "hours": hours, "sig": sig,
            "state": "ready" if same else "waiting", "as_of": same["as_of"] if same else d["as_of"],
            "lines": json.dumps([{k: ln[k] for k in ("key", "section", "text")} for ln in d["lines"]]),
            "sentences": json.dumps(same["sentences"] if same else []), "model": same["model"] if same else None})).fetchone()
        if not same:
            await enqueue(conn, p.org_id, p.user_id)
        return view(row, d, True)


# ---- the job --------------------------------------------------------------------------------------------

#: Reports on their way to the map, of every org: they share the one model.
BUSY_SQL = """SELECT EXISTS (SELECT 1 FROM jobs.procrastinate_jobs WHERE status IN ('todo', 'doing')
              AND task_name = ANY(%s) AND (scheduled_at IS NULL OR scheduled_at <= now())) AS busy"""


async def enqueue(conn, org_id: Any, user_id: Any, at: datetime | None = None) -> None:
    await jobqueue.enqueue(conn, "fv:digest_draft", queue="extract", args={"org_id": str(org_id), "user_id": str(user_id)},
                           key=f"digest_draft:{user_id}", at=at, priority=PRIORITY)


@jobqueue.tasks.task(name="digest_draft", queue="extract")
async def digest_draft(org_id: str, user_id: str) -> None:
    res, org = jobqueue.resources(), UUID(org_id)
    async with res.db.tx(org) as conn:
        row = await (await conn.execute(MINE_SQL, (org, user_id))).fetchone()
        if row is None or row["state"] != "waiting":
            return
        now = datetime.now(timezone.utc)
        busy = (await (await conn.execute(BUSY_SQL, (list(jobqueue.PIPELINE_STAGES),))).fetchone())["busy"]
        late = now - row["requested_at"] > GIVE_UP
        if busy and not late and await wanted(conn, org):
            await enqueue(conn, org_id, user_id, at=now + RETRY)
            return
    writer = getattr(res, "writer", None)
    good: list[dict[str, Any]] = []
    if late:
        reason = "busy"
    elif writer is None:
        reason = "model"
    else:
        try:
            good, dropped = await writer.write(row["lines"])
            reason = "checks"
            if dropped:   # why, not the words: they may name people or places
                log.info("digest draft: %d sentences kept, %d dropped (%s)", len(good), len(dropped),
                         "; ".join(d.split(":")[0] for d in dropped))
        except WriterUnavailable as e:
            reason = "model"
            log.warning("digest draft: %s", e)
    async with res.db.tx(org) as conn:   # unless another was asked for meanwhile
        put = await conn.execute(
            """UPDATE app.digest_draft SET state = %s, reason = %s, sentences = %s::jsonb, model = %s
               WHERE org_id = %s AND user_id = %s AND requested_at = %s""",
            ("ready" if good else "failed", None if good else reason, json.dumps(good), writer.model if good else None,
             org, user_id, row["requested_at"]))
        if not put.rowcount:
            await enqueue(conn, org_id, user_id)


async def forget_old(conn, org_id: Any) -> None:
    """Retention's daily run: a draft quotes counts and crews nobody needs a week later."""
    await conn.execute("DELETE FROM app.digest_draft WHERE org_id = %s AND requested_at < now() - make_interval(days => %s)",
                       (org_id, KEEP_DAYS))
