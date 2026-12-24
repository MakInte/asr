"""Layered org configuration (plan phase 0.6, SRV-CFG-1..3, T6.25).

Layers, from the top: `platform` (the defaults below, shipped with the release) → `tenant` (the org) →
`work_function` (per work function code) → `user` → `device`. The platform only gives defaults: any layer
may change a setting the layers above it left alone, within its range. Once a layer has set a setting
with a direction (`Setting.tighten`), the layers below it may only make it stricter: a work function
can't switch off the after-photo rule that the org switched on. An import that tries is refused
(`check_layer`), and `merge` ignores the value anyway, in case the upper layer is tightened later.

Every key must be in `SETTINGS`; anything else is refused, and no setting may name an action that would
make a phone capture (12 R10; `test_config` checks the words). Layer files reach the server as JWS signed
with an org config key whose private half the org's administrator keeps (`fieldvoice-admin config-key`,
`config-sign`, `config-import`): the server stores and checks, it never signs a layer itself. The
effective configuration a phone fetches is signed with the org's receipt key, which the phone already
pins, so nothing between the two can change it.
"""

from __future__ import annotations

import json
from dataclasses import dataclass
from typing import Any, Literal
from uuid import UUID

from .digest import jcs
from .signing import SignatureError, public_key_of, verify_jws

CONFIG_TYP = "fv-config+jws"            # a layer file, signed by the org's config key
EFFECTIVE_TYP = "fv-config-effective+jws"  # what the phone gets, signed by the org's receipt key
LAYERS = ("platform", "tenant", "work_function", "user", "device")
Layer = Literal["tenant", "work_function", "user", "device"]
Tighten = Literal["up", "down", "on", "off"] | None


@dataclass(frozen=True)
class Setting:
    kind: Literal["number", "int", "bool"]
    default: Any
    minimum: float | None = None
    maximum: float | None = None
    #: up: a larger value is stricter; down: smaller; on: true is stricter; off: false is. None: any layer
    #: may set any valid value.
    tighten: Tighten = None
    doc: str = ""


#: The platform layer. Defaults marked (default) in 15 are confirmed with the pilot (plan §2.2).
SETTINGS: dict[str, Setting] = {
    "alert_radius_mi": Setting("number", 10.0, 0.1, 100.0, None, "crews within this distance get a crew alert"),
    "roadblock_expiry_h": Setting("number", 12.0, 1.0, 168.0, None, "a roadblock alert expires after this"),
    "flooding_expiry_h": Setting("number", 24.0, 1.0, 168.0, None, "a flooding alert expires after this"),
    "duplicate_distance_ft": Setting("number", 150.0, 10.0, 5280.0, None,
                                     "an open fault of the same type this close is a possible duplicate"),
    "nearby_radius_mi": Setting("number", 5.0, 0.1, 50.0, None, "faults near me: the default radius"),
    "after_photo_required": Setting("bool", True, tighten="on",
                                    doc="a fault can't become remediated without an after photo (APP-PHO-4)"),
    "reenergize_checklist_required": Setting("bool", True, tighten="on",
                                             doc="a fault can't become verified without a Safe to Re-Energize sign-off"),
    "nearby_crews_enabled": Setting("bool", False, tighten="off",
                                    doc="crews see each other's coarse positions (X6; legal review first)"),
    "trail_interval_s": Setting("int", 30, 5, 600, None, "seconds between trail points during a shift"),
    # SEC-29: by default the trail leaves the phone only with a report. On, phones also send it every few
    # minutes during a shift (patrol coverage, X5), and the server accepts batches not tied to a report.
    "shift_trail_upload": Setting("bool", False, tighten="off",
                                  doc="phones send their trail during a shift, not only with reports "
                                      "(X5; needs a notice to workers and legal review)"),
    # Rscribe T7.5 (D2): a report waits for its scouter to check the transcript, except urgent sessions,
    # which are extracted at once and checked afterwards. Unchecked after the timeout, it is extracted from
    # what speech recognition heard and marked unverified.
    "verify_required": Setting("bool", True, doc="scouters check the transcript before a report is made"),
    "verify_timeout_min": Setting("int", 60, 5, 1440, None,
                                  "minutes a transcript waits for its check before it is used as heard"),
    # Rscribe T7.11 (D1): the roster and map show where scouters are now, from their phones' heartbeat. Off,
    # the server never stores a phone's live fix: a scouter is shown at their latest report's location.
    "live_positions": Setting("bool", False, tighten="off",
                              doc="dispatch sees scouters' live positions, not only where they last reported "
                                  "(needs a notice to workers and legal review)"),
    # Rscribe T7.19: the recommendation engine. A shift's length gives "time left" from when it started; the
    # notify radius is who hears about a new report, wider for hazards that block or endanger the road.
    "shift_length_h": Setting("number", 12.0, 1.0, 24.0, None, "how long a scouter's shift lasts, for time left"),
    "notify_radius_mi": Setting("number", 2.0, 0.1, 50.0, None,
                                "scouters this close to a new report are suggested to be told about it"),
    "notify_radius_wide_mi": Setting("number", 5.0, 0.1, 50.0, None,
                                     "the same for a wire down, a blocked road or flooding"),
    # The dispatcher's attention list (attention.py): when each rule fires.
    "attention_unassigned_min": Setting("int", 30, 1, 1440, None,
                                        "minutes a critical or high fault may wait for a crew"),
    "attention_crew_update_min": Setting("int", 120, 5, 1440, None,
                                         "minutes a crew on a work order may go without an update"),
    "attention_cluster_faults": Setting("int", 4, 2, 100, None,
                                        "this many new faults on one circuit, or close together, are pointed out"),
    "attention_cluster_window_min": Setting("int", 60, 5, 1440, None, "minutes in which those faults were filed"),
    "attention_cluster_radius_mi": Setting("number", 0.5, 0.05, 10.0, None,
                                           "how close together, for faults on no known circuit"),
    "guest_access_hours": Setting("int", 72, 1, 720, "down", "how long a storm guest account lasts at most"),
    "mfa_required": Setting("bool", True, tighten="on", doc="local accounts need a second factor"),
    # Rscribe T7.28: the vision model captions each photo (machine-made, searchable, never changes severity).
    "photo_captions": Setting("bool", False, doc="the AI model writes a short caption and tags for each photo"),
    # The digest in sentences (digestdraft.py): a labeled draft, written only when someone asks.
    "digest_ai_draft": Setting("bool", False, doc="supervisors can ask the AI model to word the storm digest, as a draft"),
    # Rscribe T7.32: every 5 minutes, NWS alerts and observations and IEM storm reports for the areas set
    # with PUT /weather-pull. The appliance's one routine outside request: off by default.
    "weather_pull": Setting("bool", False, doc="pull NWS alerts, observations and local storm reports "
                                                "(api.weather.gov, mesonet.agron.iastate.edu) every 5 minutes"),
}


class ConfigError(ValueError):
    def __init__(self, errors: list[dict[str, str]]) -> None:
        super().__init__("; ".join(f"{e['pointer']}: {e['message']}" for e in errors))
        self.errors = errors


def defaults() -> dict[str, Any]:
    return {k: s.default for k, s in SETTINGS.items()}


def validate(settings: Any) -> dict[str, Any]:
    """The layer's settings, checked against SETTINGS: known keys, right types, within range."""
    if not isinstance(settings, dict):
        raise ConfigError([{"pointer": "/settings", "message": "must be an object"}])
    errors = []
    for key, value in settings.items():
        s = SETTINGS.get(key)
        ptr = f"/settings/{key}"
        if s is None:
            errors.append({"pointer": ptr, "message": "unknown setting"})
        elif s.kind == "bool" and not isinstance(value, bool):
            errors.append({"pointer": ptr, "message": "must be true or false"})
        elif s.kind in ("number", "int") and (isinstance(value, bool) or not isinstance(value, (int, float))):
            errors.append({"pointer": ptr, "message": "must be a number"})
        elif s.kind == "int" and value != int(value):
            errors.append({"pointer": ptr, "message": "must be a whole number"})
        elif s.kind != "bool" and not (s.minimum <= value <= s.maximum):
            errors.append({"pointer": ptr, "message": f"must be between {s.minimum:g} and {s.maximum:g}"})
    if errors:
        raise ConfigError(errors)
    return dict(settings)


def looser(key: str, current: Any, new: Any) -> bool:
    """Whether `new` would loosen `current` for a setting with a direction."""
    t = SETTINGS[key].tighten
    return {"up": new < current, "down": new > current, "on": current and not new,
            "off": new and not current}.get(t, False) if t else False


@dataclass
class Effective:
    settings: dict[str, Any]
    sources: dict[str, str]              # key → the layer that set it ("platform" if none)
    ignored: list[dict[str, str]]        # values a lower layer tried that would loosen an upper one


def merge(layers: list[tuple[str, dict[str, Any]]]) -> Effective:
    """Applies `layers` (name, settings) over the platform defaults, top first."""
    out, sources, ignored = defaults(), {k: "platform" for k in SETTINGS}, []
    for name, settings in layers:
        for key, value in settings.items():
            if key not in SETTINGS:
                continue
            if sources[key] != "platform" and looser(key, out[key], value):
                ignored.append({"layer": name, "setting": key, "value": json.dumps(value),
                                "kept": json.dumps(out[key]), "set_by": sources[key]})
                continue
            out[key], sources[key] = value, name
    return Effective(out, sources, ignored)


def check_layer(above: Effective, layer: str, settings: dict[str, Any]) -> None:
    """Refuses a layer that would loosen what the layers above it set."""
    errors = [{"pointer": f"/settings/{k}", "message": f"would loosen {above.sources[k]}'s {json.dumps(above.settings[k])}"}
              for k, v in settings.items()
              if k in SETTINGS and above.sources[k] != "platform" and looser(k, above.settings[k], v)]
    if errors:
        raise ConfigError(errors)


# ---- signed layer files ----------------------------------------------------------------------


@dataclass(frozen=True)
class LayerFile:
    org_id: str
    layer: Layer
    scope: str            # "" for tenant; a work function code; a user id; a device id
    version: int
    settings: dict[str, Any]
    kid: str


def verify_layer_file(compact: str, keys: dict[str, dict[str, str]], org_id: UUID | str) -> LayerFile:
    """Checks a layer file's signature against the org's config keys {kid: jwk} and its contents."""
    try:
        h64 = compact.split(".")[0]
        from .signing import b64u_decode

        kid = json.loads(b64u_decode(h64)).get("kid")
    except (ValueError, IndexError, UnicodeDecodeError) as e:
        raise SignatureError("not a compact JWS") from e
    if kid not in keys:
        raise SignatureError("signed by a key this org has not registered (or has revoked)")
    _, payload = verify_jws(public_key_of(keys[kid]), compact, CONFIG_TYP)
    try:
        doc = json.loads(payload)
    except json.JSONDecodeError as e:
        raise SignatureError("payload is not JSON") from e
    if doc.get("org_id") != str(org_id):
        raise SignatureError("signed for another organization")
    if doc.get("layer") not in LAYERS[1:]:
        raise ConfigError([{"pointer": "/layer", "message": f"must be one of {', '.join(LAYERS[1:])}"}])
    scope = doc.get("scope", "")
    if (doc["layer"] == "tenant") != (scope == ""):
        raise ConfigError([{"pointer": "/scope", "message": "empty for tenant, required for the other layers"}])
    if not isinstance(doc.get("version"), int) or doc["version"] < 1:
        raise ConfigError([{"pointer": "/version", "message": "a whole number from 1"}])
    return LayerFile(str(org_id), doc["layer"], scope, doc["version"], validate(doc.get("settings")), kid)


def layer_payload(org_id: UUID | str, layer: str, scope: str, version: int, settings: dict[str, Any]) -> bytes:
    return jcs({"org_id": str(org_id), "layer": layer, "scope": scope, "version": version, "settings": settings})


# ---- reading -----------------------------------------------------------------------------------


async def layers_for(conn, org_id: UUID | str, *, user_id: UUID | str | None = None,
                     device_id: UUID | str | None = None,
                     work_functions: frozenset[str] = frozenset()) -> list[tuple[str, dict[str, Any]]]:
    """The newest version of each layer that applies, top first."""
    rows = await (await conn.execute(
        """SELECT DISTINCT ON (layer, scope) layer, scope, settings FROM app.config_layer
           WHERE org_id = %s AND (layer = 'tenant'
              OR (layer = 'work_function' AND scope = ANY(%s))
              OR (layer = 'user' AND scope = %s)
              OR (layer = 'device' AND scope = %s))
           ORDER BY layer, scope, version DESC""",
        (org_id, sorted(work_functions), str(user_id or ""), str(device_id or "")))).fetchall()
    order = {name: i for i, name in enumerate(LAYERS)}
    rows.sort(key=lambda r: (order[r["layer"]], r["scope"]))
    return [(r["layer"] if r["layer"] == "tenant" else f"{r['layer']}:{r['scope']}", r["settings"]) for r in rows]


async def _work_functions(conn, org_id, user_id) -> frozenset[str]:
    row = await (await conn.execute("SELECT work_functions FROM app.user_access WHERE org_id = %s AND user_id = %s",
                                    (org_id, user_id))).fetchone()
    return frozenset(row["work_functions"]) if row else frozenset()


async def effective_for(conn, p, device_id: UUID | None = None) -> Effective:
    """The caller's effective settings: platform, tenant, their work functions, them, their device."""
    wfs = await _work_functions(conn, p.org_id, p.user_id)
    return merge(await layers_for(conn, p.org_id, user_id=p.user_id, device_id=device_id, work_functions=wfs))


async def import_layer(conn, org_id: UUID | str, compact: str, actor: str, request_id: str = "") -> LayerFile:
    """Verifies a signed layer file and stores it as the newest version of its (layer, scope). Refused:
    a bad or unknown signature, another org, an unknown scope, an old version, or a loosening."""
    from . import audit

    keys = {r["kid"]: r["jwk"] for r in await (await conn.execute(
        "SELECT kid, jwk FROM app.config_key WHERE org_id = %s AND revoked_at IS NULL", (org_id,))).fetchall()}
    lf = verify_layer_file(compact, keys, org_id)
    above: list[tuple[str, dict[str, Any]]] = []
    if lf.layer == "work_function":
        if not await (await conn.execute("SELECT 1 FROM app.work_function WHERE org_id = %s AND code = %s",
                                          (org_id, lf.scope))).fetchone():
            raise ConfigError([{"pointer": "/scope", "message": "no such work function"}])
        above = await layers_for(conn, org_id)
    elif lf.layer == "user":
        user = await (await conn.execute("SELECT id FROM app.app_user WHERE org_id = %s AND id::text = %s",
                                         (org_id, lf.scope))).fetchone()
        if user is None:
            raise ConfigError([{"pointer": "/scope", "message": "no such user"}])
        above = await layers_for(conn, org_id, work_functions=await _work_functions(conn, org_id, user["id"]))
    elif lf.layer == "device":
        dev = await (await conn.execute("SELECT user_id FROM app.device WHERE org_id = %s AND id::text = %s",
                                        (org_id, lf.scope))).fetchone()
        if dev is None:
            raise ConfigError([{"pointer": "/scope", "message": "no such device"}])
        above = await layers_for(conn, org_id, user_id=dev["user_id"],
                                 work_functions=await _work_functions(conn, org_id, dev["user_id"]))
    check_layer(merge(above), lf.layer, lf.settings)
    await conn.execute("SELECT pg_advisory_xact_lock(hashtext('config:' || %s || ':' || %s || ':' || %s))",
                       (str(org_id), lf.layer, lf.scope))
    latest = await (await conn.execute(
        "SELECT max(version) AS v FROM app.config_layer WHERE org_id = %s AND layer = %s AND scope = %s",
        (org_id, lf.layer, lf.scope))).fetchone()
    if latest["v"] is not None and lf.version <= latest["v"]:
        raise ConfigError([{"pointer": "/version", "message": f"must be newer than {latest['v']}"}])
    from psycopg.types.json import Jsonb

    await conn.execute(
        """INSERT INTO app.config_layer (org_id, layer, scope, version, settings, jws, kid, imported_by)
           VALUES (%s, %s, %s, %s, %s, %s, %s, %s)""",
        (org_id, lf.layer, lf.scope, lf.version, Jsonb(lf.settings), compact, lf.kid, actor))
    await audit.record(conn, org_id, actor, "config.layer_imported", f"{lf.layer}:{lf.scope}",
                       {"version": lf.version, "kid": lf.kid, "settings": lf.settings}, request_id)
    return lf


# ---- the api ----------------------------------------------------------------------------------

from fastapi import APIRouter, Depends, Request  # noqa: E402

from .auth import READ  # noqa: E402
from .db import Principal  # noqa: E402
from .deps import require  # noqa: E402

router = APIRouter(tags=["config"])


@router.get("/config", operation_id="getConfig")
async def get_config(request: Request, p: Principal = Depends(require(READ))):
    """The caller's effective settings, which layer set each, and the same signed with the org's receipt key
    (`fv-config-effective+jws`) for the phone to check against the key it pinned at enrolment."""
    from datetime import UTC, datetime

    from .signing import sign_jws

    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        device = None
        if p.jkt is not None:
            row = await (await conn.execute(
                "SELECT id FROM app.device WHERE user_id = %s AND jkt = %s AND revoked_at IS NULL",
                (p.user_id, p.jkt))).fetchone()
            device = row["id"] if row else None
        eff = await effective_for(conn, p, device)
        key = await request.app.state.receipt_keys.current(conn, p.org_id)
    issued = datetime.now(UTC).isoformat(timespec="seconds").replace("+00:00", "Z")
    body = {"org_id": str(p.org_id), "user_id": str(p.user_id), "device_id": str(device) if device else None,
            "issued_at": issued, "settings": eff.settings}
    return {**body, "sources": eff.sources,
            "jws": sign_jws(key.private, {"typ": EFFECTIVE_TYP, "kid": key.kid}, jcs(body))}
