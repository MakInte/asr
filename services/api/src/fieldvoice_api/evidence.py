"""Evidence pack per work order (plan 5.3, X14): one zip a records officer, an insurer or a court can check
away from the appliance with `tools/birdseye-verify.py pack`.

`GET /work-orders/{wo_id}/evidence-pack` (supervisors, admins, auditors). The pack holds, for the work order
and the faults on it (work_order_flag), the reports filed from them and the sessions those came from:

  work_order.json              the work order and its revisions
  faults/<flag>.json           each fault and its status history, with the other faults in its group of
                               duplicates (Rscribe T7.21): each report of the hazard keeps its own evidence
  groups/<grp>.json            each such group and its links
  reports/<rid>.json           each report and its Revisions (confirmations, edits)
  sessions/<sid>/session.json  the device's sealed manifest, its device signature and the device's key
  sessions/<sid>/audio/NNNNN.flac   the audio, decrypted (hardened sessions through the unwrap service)
  sessions/<sid>/receipt.jws   the session receipt, re-issued now by the org key from the stored fields
  sessions/<sid>/transcript.json    machine transcripts and people's corrections
  photos/<pid>.json, .jpg      before/after photos (decrypted) with the device-signed photo manifest
  sign_offs/<id>.json          sign-offs, corrections included
  messages/<id>.json           dispatch messages that refer to the work order, its faults or its reports
                               (Rscribe T7.16), with each recipient's receipt
  audit/events.jsonl           every audit event about these objects, with its hashes
  audit/proofs.json            each event's RFC 9162 inclusion proof into its checkpoint
  audit/checkpoints.json       those checkpoints with their RFC 3161 time-stamp tokens
  audit/anchors/<day>.jws      the daily anchor files that already cover them
  audit/tsa.pem                the local TSA's certificate
  manifest.json, manifest.jws  every file's SHA-256, signed by the org's receipt key

A checkpoint is made first, so every event so far is covered and time-stamped; a checkpoint made today is
in tomorrow's anchor file, which the verifier takes with `--anchor`. Making a pack is audited
(`evidence_pack.made`, with the manifest's SHA-256), so the pack itself is anchored later.

The receipt the phone got at upload was never stored; the pack's is signed now over the same fields, and
the verifier checks those fields against the audio and the device-signed manifest.
"""

from __future__ import annotations

import base64
import hashlib
import json
import tempfile
import zipfile
from datetime import UTC, date, datetime
from decimal import Decimal
from typing import Annotated, Any
from uuid import UUID

from cryptography.hazmat.primitives import serialization
from fastapi import APIRouter, Depends, Path, Request
from fastapi.responses import StreamingResponse

from . import anchoring, audit
from . import tsa as tsa_mod
from .access import permit
from .db import Principal
from .digest import jcs
from .problems import not_found
from .sessions import expected_digests, hardened, iso
from .signing import ReceiptKeys, sign_jws

router = APIRouter(tags=["operations"])

PACK_TYP = "fv-evidence-pack+jws"
PACK_TYPE = "birdseye-evidence-pack"
WO = r"^wo_[0-9a-f]{32}$"
SPOOL_BYTES = 64 * 1024 * 1024
PHOTO_EXT = {"image/jpeg": "jpg", "image/png": "png", "image/webp": "webp"}


def plain(v: Any) -> Any:
    """A database value as JSON: times in UTC ISO 8601, bytes as hex, ids as strings."""
    if isinstance(v, dict):
        return {k: plain(x) for k, x in v.items()}
    if isinstance(v, (list, tuple)):
        return [plain(x) for x in v]
    if isinstance(v, datetime):
        return iso(v)
    if isinstance(v, date):
        return v.isoformat()
    if isinstance(v, (bytes, memoryview)):
        return bytes(v).hex()
    if isinstance(v, (UUID, Decimal)):
        return str(v)
    return v


def dumps(obj: Any) -> bytes:
    return json.dumps(plain(obj), indent=2, sort_keys=True, ensure_ascii=False).encode() + b"\n"


async def rows(conn, sql: str, *args) -> list[dict[str, Any]]:
    """Rows without PostGIS columns (a `geom` comes back as GeoJSON in `location`) or the search index."""
    out = []
    for r in await (await conn.execute(sql, args)).fetchall():
        r = dict(r)
        r.pop("geom", None)
        r.pop("search", None)
        out.append(r)
    return out


GEO = "ST_AsGeoJSON(geom)::jsonb AS location"


class Pack:
    """The zip as it is written; each file's digest goes in the manifest."""

    def __init__(self, at: datetime) -> None:
        self.file = tempfile.SpooledTemporaryFile(max_size=SPOOL_BYTES)
        self.zip = zipfile.ZipFile(self.file, "w")
        self.when = at.astimezone(UTC).timetuple()[:6]
        self.files: list[dict[str, Any]] = []

    def add(self, path: str, data: bytes, compress: bool = True) -> None:
        info = zipfile.ZipInfo(path, date_time=self.when)
        info.compress_type = zipfile.ZIP_DEFLATED if compress else zipfile.ZIP_STORED
        info.external_attr = 0o644 << 16
        self.zip.writestr(info, data)
        self.files.append({"path": path, "sha256": hashlib.sha256(data).hexdigest(), "bytes": len(data)})

    def close(self):
        self.zip.close()
        self.file.seek(0)
        return self.file


async def _audio(request: Request, session: dict, chunks: list[dict]) -> tuple[list[bytes | None], str | None]:
    from .pipeline.jobs import StageFailed, chunk_audio
    from types import SimpleNamespace

    res = SimpleNamespace(store=request.app.state.store, unwrapper=request.app.state.unwrapper)
    try:
        return list(await chunk_audio(res, session, chunks)), None
    except StageFailed as e:
        return [None] * len(chunks), str(e)
    except Exception as e:  # noqa: BLE001  # a deleted object (retention) leaves a gap, said in the manifest
        return [None] * len(chunks), f"the audio could not be read ({type(e).__name__})"


@router.get("/work-orders/{wo_id}/evidence-pack", operation_id="getEvidencePack")
async def evidence_pack(wo_id: Annotated[str, Path(pattern=WO)], request: Request,
                        p: Principal = Depends(permit("evidence.export"))) -> StreamingResponse:
    settings, db = request.app.state.settings, request.app.state.db
    tsa = tsa_mod.from_settings(settings)
    async with db.as_principal(p, request.state.request_id) as conn:
        if not await (await conn.execute("SELECT 1 FROM app.work_order WHERE id = %s", (wo_id,))).fetchone():
            raise not_found("no such work order")
        await anchoring.checkpoint(conn, p.org_id, tsa)      # every event so far is covered and time-stamped

    made_at = datetime.now(UTC)
    pack, notes = Pack(made_at), []
    async with db.as_principal(p, request.state.request_id) as conn:
        wo = (await rows(conn, "SELECT * FROM app.work_order WHERE id = %s", wo_id))[0]
        wo_revs = await rows(conn, "SELECT * FROM app.entity_revision WHERE entity = 'work_order' AND entity_id = %s "
                                   "ORDER BY version", wo_id)
        pack.add("work_order.json", dumps({"work_order": wo, "revisions": wo_revs}))

        flag_ids = [r["flag_id"] for r in await rows(
            conn, "SELECT flag_id FROM app.work_order_flag WHERE work_order_id = %s ORDER BY flag_id", wo_id)]
        group_ids = [r["group_id"] for r in await rows(
            conn, "SELECT DISTINCT group_id FROM app.hazard_flag WHERE id = ANY(%s) AND group_id IS NOT NULL "
                  "ORDER BY group_id", flag_ids)]
        flag_ids = [r["id"] for r in await rows(
            conn, "SELECT id FROM app.hazard_flag WHERE id = ANY(%s) OR group_id = ANY(%s) ORDER BY id",
            flag_ids, group_ids)]
        link_ids: list[str] = []
        for gid in group_ids:
            group = (await rows(conn, "SELECT * FROM app.fault_group WHERE id = %s", gid))[0]
            links = await rows(conn, "SELECT l.* FROM app.fault_link l JOIN app.hazard_flag fa ON fa.id = l.a "
                                     "JOIN app.hazard_flag fb ON fb.id = l.b WHERE fa.group_id = %s "
                                     "AND fb.group_id = %s ORDER BY l.created_at, l.id", gid, gid)
            link_ids += [lk["id"] for lk in links]
            pack.add(f"groups/{gid}.json", dumps({"group": group, "links": links}))
        flags = await rows(conn, f"SELECT *, {GEO} FROM app.hazard_flag WHERE id = ANY(%s) ORDER BY id", flag_ids)
        for f in flags:
            revs = await rows(conn, f"SELECT *, {GEO} FROM app.hazard_flag_revision WHERE flag_id = %s "
                                    "ORDER BY version", f["id"])
            pack.add(f"faults/{f['id']}.json", dumps({"fault": f, "revisions": revs}))

        report_ids = sorted({f["report_id"] for f in flags if f["report_id"]})
        reports = await rows(conn, "SELECT * FROM app.report WHERE id = ANY(%s) ORDER BY id", report_ids)
        for r in reports:
            revs = await rows(conn, "SELECT * FROM app.report_revision WHERE report_id = %s ORDER BY version, id",
                              r["id"])
            pack.add(f"reports/{r['id']}.json", dumps({"report": r, "revisions": revs}))

        sids = sorted({r["session_id"] for r in reports})
        key = await ReceiptKeys(settings.receipt_key_secret).current(conn, p.org_id)
        org_keys = [{"kid": k["kid"], "version": k["version"], "jwk": k["jwk"]} for k in await rows(
            conn, "SELECT kid, version, jwk FROM app.receipt_key ORDER BY version")]
        audio_subjects = []
        for sid in sids:
            s = (await rows(conn, "SELECT * FROM app.session WHERE id = %s", sid))[0]
            chunks = await rows(conn, "SELECT seq, object_key, sha256, bytes, codec, encrypted, offset_ms, dur_ms, "
                                      "deleted_at FROM app.audio_chunk WHERE session_id = %s ORDER BY seq", sid)
            dev = await (await conn.execute("SELECT public_key FROM app.device WHERE id = %s",
                                            (s["device_id"],))).fetchone()
            spki = bytes(dev["public_key"]) if dev and dev["public_key"] else None
            pack.add(f"sessions/{sid}/session.json", dumps({
                "session": {k: s[k] for k in ("id", "user_id", "device_id", "t0_utc", "state", "finalized_at",
                                              "completed_at", "manifest", "manifest_jws")},
                "manifest_sha256": bytes(s["manifest_sha256"]).hex() if s["manifest_sha256"] else None,
                "device_public_key": base64.b64encode(spki).decode() if spki else None,
                "chunks": [{k: c[k] for k in ("seq", "sha256", "bytes", "codec", "encrypted", "offset_ms", "dur_ms")}
                           for c in chunks]}))
            purged = [c for c in chunks if c["deleted_at"] is not None]
            if purged:    # retention (plan 5.5): the hashes stay in session.json and the receipt
                first = min(c["deleted_at"] for c in purged)
                audio, why = [None] * len(chunks), (f"{len(purged)} of {len(chunks)} chunks deleted under the "
                                                    f"retention rule (first on {first:%Y-%m-%d})")
            else:
                audio, why = await _audio(request, s, chunks)
            if why:
                notes.append(f"session {sid}: audio not included: {why}")
            for c, data in zip(chunks, audio):
                audio_subjects.append(f"{sid}/{c['seq']}")
                if data is not None:
                    pack.add(f"sessions/{sid}/audio/{c['seq']:05d}.{'flac' if c['codec'] == 'flac' else 'bin'}",
                             data, compress=False)
            if s["completed_at"] is not None and s["manifest_sha256"] is not None:
                digests = expected_digests(s) if hardened(s) else {c["seq"]: bytes(c["sha256"]) for c in chunks}
                fields = {"session_id": sid,
                          "chunks": [{"seq": c["seq"], "sha256": digests[c["seq"]].hex()} for c in chunks],
                          "manifest_sha256": bytes(s["manifest_sha256"]).hex(), "stored_at": iso(s["completed_at"])}
                pack.add(f"sessions/{sid}/receipt.jws", key.sign_receipt(fields).encode())
            else:
                notes.append(f"session {sid}: not complete, so no receipt")
            pack.add(f"sessions/{sid}/transcript.json", dumps({
                "transcripts": await rows(conn, "SELECT * FROM app.session_transcript WHERE session_id = %s "
                                                "ORDER BY created_at", sid),
                "corrections": await rows(conn, "SELECT * FROM app.transcript_correction WHERE session_id = %s "
                                                "ORDER BY created_at", sid),
                "results": await rows(conn, "SELECT * FROM app.session_result WHERE session_id = %s", sid)}))

        photos = await rows(conn, f"SELECT *, {GEO} FROM app.photo WHERE flag_id = ANY(%s) OR session_id = ANY(%s) "
                                  "ORDER BY taken_at, id", flag_ids, sids)
        for ph in photos:
            dev = await (await conn.execute("SELECT public_key FROM app.device WHERE id = %s",
                                            (ph["device_id"],))).fetchone()
            spki = bytes(dev["public_key"]) if dev and dev["public_key"] else None
            pack.add(f"photos/{ph['id']}.json", dumps({
                "photo": {k: v for k, v in ph.items() if k != "object_key"},
                "device_public_key": base64.b64encode(spki).decode() if spki else None}))
            if ph["content_deleted_at"] is not None:
                notes.append(f"photo {ph['id']}: content deleted under the retention rule on "
                             f"{ph['content_deleted_at']:%Y-%m-%d}")
                continue
            try:
                from . import sealed

                blob = await request.app.state.store.get(ph["object_key"])
                data = sealed.unseal(settings.content_key_secret, str(p.org_id), ph["object_key"], blob)
                pack.add(f"photos/{ph['id']}.{PHOTO_EXT.get(ph['content_type'], 'bin')}", data, compress=False)
            except Exception as e:  # noqa: BLE001
                notes.append(f"photo {ph['id']}: content not included ({type(e).__name__})")

        sign_offs = await rows(conn, f"SELECT *, {GEO} FROM app.sign_off WHERE work_order_id = %s "
                                     "OR flag_id = ANY(%s) ORDER BY signed_at, id", wo_id, flag_ids)
        for so in sign_offs:
            pack.add(f"sign_offs/{so['id']}.json", dumps({"sign_off": so}))

        messages = await rows(conn, "SELECT * FROM app.dispatch_message WHERE ref_work_order_id = %s "
                                    "OR ref_flag_id = ANY(%s) OR ref_report_id = ANY(%s) ORDER BY id",
                              wo_id, flag_ids, report_ids)
        for m in messages:
            pack.add(f"messages/{m['id']}.json", dumps({
                "message": {k: v for k, v in m.items() if k not in ("idempotency_key", "request_sha256")},
                "receipts": await rows(conn, "SELECT * FROM app.message_receipt WHERE message_id = %s "
                                             "ORDER BY user_id", m["id"])}))

        # The audit events about all of it, up to the checkpoint just made, with their inclusion proofs.
        subjects = [wo_id, *flag_ids, *group_ids, *link_ids, *report_ids, *sids, *[ph["id"] for ph in photos],
                    *[so["id"] for so in sign_offs], *[m["id"] for m in messages], *audio_subjects]
        cps = await (await conn.execute(
            f"SELECT {anchoring.CHECKPOINT_COLUMNS} FROM app.audit_checkpoint WHERE org_id = %s ORDER BY seq",
            (p.org_id,))).fetchall()
        last = cps[-1]["last_seq"] if cps else 0
        events = await (await conn.execute(
            "SELECT * FROM app.audit_event WHERE org_id = %s AND subject = ANY(%s) AND seq <= %s ORDER BY seq",
            (p.org_id, subjects, last))).fetchall()
        covering = {}
        proofs = []
        for e in events:
            c = next(c for c in cps if c["first_seq"] <= e["seq"] <= c["last_seq"])
            if c["seq"] not in covering:
                hs = await (await conn.execute(
                    "SELECT hash FROM app.audit_event WHERE org_id = %s AND seq BETWEEN %s AND %s ORDER BY seq",
                    (p.org_id, c["first_seq"], c["last_seq"]))).fetchall()
                covering[c["seq"]] = (c, [bytes(h["hash"]) for h in hs])
            hs = covering[c["seq"]][1]
            i = e["seq"] - c["first_seq"]
            proofs.append({"seq": e["seq"], "checkpoint": c["seq"], "index": i, "size": len(hs),
                           "path": [x.hex() for x in anchoring.inclusion_proof(i, hs)]})
        pack.add("audit/events.jsonl", "".join(anchoring.jsonl(e) + "\n" for e in events).encode())
        pack.add("audit/proofs.json", dumps(proofs))
        cp_json = [anchoring.checkpoint_json(p.org_id, c) for c, _ in
                   (covering[n] for n in sorted(covering))]
        pack.add("audit/checkpoints.json", dumps(cp_json))
        days = sorted({c["at"].astimezone(UTC).date() for c, _ in covering.values()})
        anchors = await (await conn.execute(
            "SELECT day, jws FROM app.audit_anchor_file WHERE org_id = %s AND day = ANY(%s) ORDER BY day",
            (p.org_id, days))).fetchall()
        for a in anchors:
            pack.add(f"audit/anchors/{a['day'].isoformat()}.jws", a["jws"].encode())
        later = sorted(set(days) - {a["day"] for a in anchors})
        if later:
            notes.append("no anchor file yet for " + ", ".join(d.isoformat() for d in later)
                         + ": verify again with it (--anchor) once it is made")
        cert = tsa_mod.cert_from_settings(settings)
        if cert is not None:
            pack.add("audit/tsa.pem", cert.public_bytes(serialization.Encoding.PEM))
        else:
            notes.append("no TSA is configured: checkpoints carry no time-stamp")

        manifest = {"type": PACK_TYPE, "version": 1, "org_id": str(p.org_id), "work_order_id": wo_id,
                    "made_at": iso(made_at), "made_by": str(p.user_id), "org_keys": org_keys,
                    "files": pack.files, "notes": notes}
        body = jcs(manifest)
        jws = sign_jws(key.private, {"typ": PACK_TYP, "kid": key.kid, "jwk": key.jwk}, body)
        await audit.record(conn, p.org_id, str(p.user_id), "evidence_pack.made", wo_id,
                           {"manifest_sha256": hashlib.sha256(body).hexdigest(), "files": len(pack.files),
                            "events": len(events)}, request.state.request_id)
    pack.add("manifest.json", body)
    pack.add("manifest.jws", jws.encode())
    out = pack.close()

    def stream():
        try:
            while chunk := out.read(1024 * 1024):
                yield chunk
        finally:
            out.close()

    return StreamingResponse(stream(), media_type="application/zip", headers={
        "Content-Disposition": f'attachment; filename="evidence-{wo_id}-{made_at:%Y%m%dT%H%M%SZ}.zip"',
        "Cache-Control": "no-store"})
