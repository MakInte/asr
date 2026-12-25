"""Photo captions (Rscribe plan T7.28): the `fv:caption` job and what reads `app.photo_caption`.

Optional, per org: with the org setting `photo_captions` on, each photo stored (not a drawing layer) gets a
short caption and two lists of tags from the vision model:

* `equipment`: what utility equipment is visible (EQUIPMENT);
* `damage`: what damage is visible (DAMAGE), `none_visible` when the model sees none.

The model is the extraction model itself (T7.4 chose Qwen3-VL-30B-A3B-Instruct, which reads images): the same
llama-server started with `--mmproj` (the vision projector, about 1.1 GB) and `--image-max-tokens`, so a
12-megapixel photo costs no more than a small one. A llama-server without `--mmproj` refuses images: the job
then logs it and leaves the photo uncaptioned.

What a caption is and isn't:

* it is **machine-made**, and says so wherever it is shown (`machine_made: true`, the model's name);
* it is shown with the photo (`Photo.caption`: the photo's own endpoints and the report view), as a feed item
  (`photo_captioned`), and it is searchable (`GET /photos/search`, Postgres full-text search);
* it **never changes severity**, nor anything else about a fault or report: nothing reads the tags to decide.

The photo is decrypted in memory only (sealed.py), checked against its stored hash, sent to the model on the
appliance's own `ai` network and dropped; no plaintext reaches a disk. The prompt tells the model not to
describe people, faces, licence plates or house numbers.
"""

from __future__ import annotations

import asyncio
import base64
import hashlib
import json
import logging
import urllib.error
import urllib.request
from typing import Any
from uuid import UUID

import procrastinate

from . import config, feed, jobqueue, sealed
from .pipeline.schema_subset import validate

log = logging.getLogger(__name__)

CAPTION_MAX = 160
MAX_TAGS = 8
EQUIPMENT = ("pole", "crossarm", "insulator", "conductor", "transformer", "cutout", "recloser", "switch",
             "regulator", "capacitor", "meter", "streetlight", "guy_wire", "service_drop", "pad_mount",
             "vehicle", "tree")
DAMAGE = ("none_visible", "wire_down", "broken_pole", "leaning_pole", "broken_crossarm", "tree_on_line",
          "vegetation_contact", "burn_or_fire", "damaged_transformer", "damaged_insulator", "flooding",
          "road_blocked", "other_damage")

PROMPT = """You describe one photo taken by a utility field worker, for a dispatcher who can't see it yet.

caption: one plain sentence, at most 25 words: what the photo shows, the equipment and any damage. Say only
what is visible; don't guess causes, places, ids or how urgent it is. Don't describe people, faces, licence
plates or house numbers.
equipment: each kind of utility equipment you can see (tree and vehicle only when they matter to the
equipment). Empty if none.
damage: the damage or hazards you can clearly see, the same things your caption says; ["none_visible"] only
when you see none. Name a tag only when the photo plainly shows it, not when it might be there; most photos
need one or two. What the tags mean:
- wire_down: a conductor on or near the ground or a road, not just sagging;
- broken_pole: a pole snapped or split; leaning_pole: a pole tilted out of plumb but whole;
- broken_crossarm: a crossarm broken or hanging;
- tree_on_line: a tree or large limb resting on wires; vegetation_contact: branches touching or growing into
  wires;
- burn_or_fire: flame, smoke, sparks, arcing or scorch marks on equipment;
- damaged_transformer, damaged_insulator: visibly cracked, burst, burnt or hanging off;
- flooding: standing or running water over a road or ground; road_blocked: a road closed or obstructed;
- other_damage: damage that fits no other tag."""

SCHEMA: dict[str, Any] = {
    "type": "object",
    "properties": {
        "caption": {"type": "string", "minLength": 1, "maxLength": CAPTION_MAX},
        "equipment": {"type": "array", "items": {"enum": list(EQUIPMENT)}, "maxItems": MAX_TAGS},
        "damage": {"type": "array", "items": {"enum": list(DAMAGE)}, "minItems": 1, "maxItems": MAX_TAGS},
    },
    "required": ["caption", "equipment", "damage"],
    "additionalProperties": False,
}


class CaptionerUnavailable(Exception):
    """The model didn't answer, or answered something that doesn't fit: worth trying again later."""


class CaptionerRefused(Exception):
    """The model server won't take images (no `--mmproj`): trying again won't help."""


def tidy(out: dict[str, Any]) -> dict[str, Any]:
    """The model's answer, cleaned: whitespace collapsed, the caption cut at a word, tags in first-seen order
    without repeats, `none_visible` dropped when other damage is named."""
    text = " ".join(str(out.get("caption", "")).split())
    if len(text) > CAPTION_MAX:
        text = text[:CAPTION_MAX].rsplit(" ", 1)[0].rstrip(",;:") + "…"
    equipment = [t for i, t in enumerate(out.get("equipment") or []) if t in EQUIPMENT
                 and t not in out["equipment"][:i]][:MAX_TAGS]
    damage = [t for i, t in enumerate(out.get("damage") or []) if t in DAMAGE and t not in out["damage"][:i]]
    if len(damage) > 1:
        damage = [t for t in damage if t != "none_visible"]
    return {"text": text, "equipment": equipment, "damage": damage[:MAX_TAGS] or ["none_visible"]}


def search_text(c: dict[str, Any]) -> str:
    """What full-text search reads: the caption and the tags as words (`wire_down` → "wire down")."""
    return " ".join([c["text"], *(t.replace("_", " ") for t in (*c["equipment"], *c["damage"])
                                 if t != "none_visible")])


class LlmCaptioner:
    """The extraction model's llama-server (any OpenAI-compatible chat endpoint that takes `image_url`
    parts), held to SCHEMA."""

    def __init__(self, url: str, model: str, timeout_s: float = 60.0) -> None:
        self.url = url.rstrip("/") + "/chat/completions"
        self.model, self.timeout_s = model, timeout_s

    async def caption(self, data: bytes, content_type: str) -> dict[str, Any]:
        return tidy(await asyncio.to_thread(self._call, data, content_type))

    def _call(self, data: bytes, content_type: str) -> dict[str, Any]:
        image = f"data:{content_type};base64,{base64.b64encode(data).decode()}"
        body = {"model": self.model, "temperature": 0, "max_tokens": 200,
                "messages": [{"role": "system", "content": PROMPT},
                             {"role": "user", "content": [
                                 {"type": "image_url", "image_url": {"url": image}},
                                 {"type": "text", "text": "Describe this photo."}]}],
                "response_format": {"type": "json_schema", "json_schema": {"name": "caption", "schema": SCHEMA}},
                "chat_template_kwargs": {"enable_thinking": False}}
        req = urllib.request.Request(self.url, data=json.dumps(body).encode(), method="POST",
                                     headers={"Content-Type": "application/json"})
        try:
            with urllib.request.urlopen(req, timeout=self.timeout_s) as r:  # noqa: S310 (local URL only)
                raw = json.load(r)["choices"][0]["message"]["content"]
            out = json.loads(raw)
        except urllib.error.HTTPError as e:
            said = e.read()[:300].decode(errors="replace")
            # llama-server without --mmproj: 500 "image input is not supported - hint: ... provide the mmproj"
            if "mmproj" in said.lower() or ("image" in said.lower() and "not supported" in said.lower()):
                raise CaptionerRefused(f"the model server takes no images (start it with --mmproj): {said}") from e
            raise CaptionerUnavailable(f"the model answered {e.code}: {said}") from e
        except (urllib.error.URLError, TimeoutError, KeyError, IndexError, ValueError, TypeError) as e:
            raise CaptionerUnavailable(f"the model didn't answer: {e}") from e
        if not isinstance(out, dict) or validate(SCHEMA, out):
            raise CaptionerUnavailable(f"the model's answer doesn't fit the schema: {out!r:.200}")
        return out


# ---- what reads captions -------------------------------------------------------------------------------

CAPTION_COLS = "photo_id, text, equipment, damage, model, created_at"


def view(c: dict[str, Any] | None) -> dict[str, Any] | None:
    if c is None:
        return None
    return {"text": c["text"], "equipment": list(c["equipment"]), "damage": list(c["damage"]),
            "machine_made": True, "model": c["model"], "created_at": c["created_at"].isoformat()}


async def of(conn, photo_ids: list[str]) -> dict[str, dict[str, Any]]:
    """{photo id: caption row} for those of [photo_ids] that have one."""
    if not photo_ids:
        return {}
    rows = await (await conn.execute(f"SELECT {CAPTION_COLS} FROM app.photo_caption WHERE photo_id = ANY(%s)",
                                     (list(photo_ids),))).fetchall()
    return {r["photo_id"]: r for r in rows}


async def attach(conn, rows: list[dict[str, Any]]) -> list[dict[str, Any]]:
    """[rows] (app.photo rows) each with its `caption` row, or None."""
    caps = await of(conn, [r["id"] for r in rows])
    return [{**r, "caption": caps.get(r["id"])} for r in rows]


# ---- the job --------------------------------------------------------------------------------------------


async def wanted(conn, org_id: Any) -> bool:
    return bool(config.merge(await config.layers_for(conn, org_id)).settings["photo_captions"])


async def enqueue(conn, org_id: Any, photo_id: str) -> None:
    """In the caller's transaction: caption [photo_id] once it commits (`fv:caption`, queue `extract`)."""
    await jobqueue.enqueue(conn, "fv:caption", queue="extract", args={"org_id": str(org_id), "photo_id": photo_id},
                           key=f"caption:{photo_id}")


PHOTO_SQL = """SELECT id, object_key, sha256, content_type, layer, content_deleted_at, flag_id, session_id, uploaded_by,
                      ST_X(geom::geometry) AS lon, ST_Y(geom::geometry) AS lat
               FROM app.photo WHERE id = %s"""


# A model that is down or restarting: try again for about twenty minutes, then leave the photo uncaptioned.
@jobqueue.tasks.task(name="caption", queue="extract", retry=procrastinate.RetryStrategy(
    max_attempts=6, wait=30, linear_wait=60, retry_exceptions={CaptionerUnavailable}))
async def caption(org_id: str, photo_id: str) -> None:
    res = jobqueue.resources()
    captioner = getattr(res, "captioner", None)
    secret = getattr(res.settings, "content_key_secret", None) if res.settings is not None else None
    if captioner is None or not secret:
        return
    org = UUID(org_id)
    async with res.db.tx(org) as conn:
        photo = await (await conn.execute(PHOTO_SQL, (photo_id,))).fetchone()
        if (photo is None or photo["layer"] != "photo" or photo["content_deleted_at"] is not None
                or not await wanted(conn, org)):
            return
        done = await (await conn.execute("SELECT model FROM app.photo_caption WHERE photo_id = %s",
                                         (photo_id,))).fetchone()
        if done is not None and done["model"] == captioner.model:
            return
    try:
        data = sealed.unseal(secret, org_id, photo["object_key"], await res.store.get(photo["object_key"]))
    except (KeyError, FileNotFoundError):
        return                                         # deleted meanwhile
    except sealed.SealError as e:
        log.warning("caption: photo %s doesn't open: %s", photo_id, e)
        return
    if hashlib.sha256(data).digest() != bytes(photo["sha256"]):
        log.warning("caption: photo %s doesn't match its hash", photo_id)
        return
    try:
        c = await captioner.caption(data, photo["content_type"])
    except CaptionerRefused as e:
        log.warning("caption: %s", e)
        return
    finally:
        del data                                       # the plaintext lives only for the model call
    async with res.db.tx(org) as conn:
        gone = await (await conn.execute("SELECT content_deleted_at IS NOT NULL AS gone FROM app.photo WHERE id = %s",
                                         (photo_id,))).fetchone()
        if gone is None or gone["gone"]:
            return
        row = await (await conn.execute(
            f"""INSERT INTO app.photo_caption (org_id, photo_id, text, equipment, damage, model, search)
                VALUES (%s, %s, %s, %s, %s, %s, to_tsvector('english', %s))
                ON CONFLICT (org_id, photo_id) DO UPDATE SET text = EXCLUDED.text, equipment = EXCLUDED.equipment,
                  damage = EXCLUDED.damage, model = EXCLUDED.model, search = EXCLUDED.search, created_at = now()
                RETURNING {CAPTION_COLS}""",
            (org, photo_id, c["text"], c["equipment"], c["damage"], captioner.model, search_text(c)))).fetchone()
        await feed.photo_captioned(conn, org, photo, view(row))

