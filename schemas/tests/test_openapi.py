"""T0.7: openapi.yaml lints, every $ref resolves, credentials follow 12 R5, and nothing remote can start capture (12 R10).

Run: uv run --no-project --with pytest --with jsonschema --with pyyaml --with openapi-spec-validator pytest schemas
"""
import json
import re
from pathlib import Path
from urllib.parse import urldefrag

import pytest
import yaml
from openapi_spec_validator import validate as validate_openapi

ROOT = Path(__file__).resolve().parents[1]
SPEC_PATH = ROOT / "openapi.yaml"
SPEC = yaml.safe_load(SPEC_PATH.read_text())
METHODS = {"get", "put", "post", "delete", "patch", "head", "options", "trace"}


def operations():
    for path, item in SPEC["paths"].items():
        for method, op in item.items():
            if method in METHODS:
                yield path, method, op


OPS = list(operations())

# The plan's minimum slice (13, T0.7). Adding an operation is a deliberate act: update this list.
EXPECTED = {
    ("put", "/sessions/{sid}"): "putSession",
    ("get", "/sessions/{sid}"): "getSession",
    ("put", "/sessions/{sid}/chunks/{seq}"): "putChunk",
    ("head", "/sessions/{sid}/chunks/{seq}"): "headChunk",
    ("put", "/sessions/{sid}/events/{part}"): "putEvents",
    ("put", "/sessions/{sid}/partial-events"): "putPartialEvents",  # hazard fast path (T3.6)
    ("put", "/sessions/{sid}/draft"): "putDraft",  # the phone's draft transcript (T5.17)
    ("post", "/sessions/{sid}/finalize"): "finalizeSession",
    ("delete", "/sessions/{sid}"): "cancelSession",  # the worker trashed it before it was sealed
    ("post", "/sessions/{sid}/discard"): "discardSession",  # the worker trashed it after it was sealed
    ("get", "/sessions/{sid}/result"): "getSessionResult",
    ("get", "/devices/attestation-challenge"): "getAttestationChallenge",  # unauthenticated (T5.3)
    ("post", "/devices"): "registerDevice",
    ("put", "/devices/{id}/trail/{batch_id}"): "putTrailBatch",
    ("put", "/devices/{id}/push-token"): "putPushToken",
    ("post", "/reports/{rid}/confirmations"): "confirmReport",
    ("post", "/reports/{rid}/revisions"): "reviseReport",
    ("post", "/telemetry/metrics"): "postMetrics",  # the phone's metrics, content-free (T5.18)
    ("post", "/support/tickets"): "postSupportTicket",  # report a problem, content-free (T6.21)
    ("get", "/support/tickets"): "listSupportTickets",  # the worker's tickets and support's replies (T6.21)
    ("post", "/hazard-flags"): "createHazardFlag",  # faults (plan 14 T6.6, T6.12)
    ("get", "/hazard-flags"): "listHazardFlags",
    ("get", "/hazard-flags/{fid}"): "getHazardFlag",
    ("post", "/hazard-flags/{fid}/transitions"): "transitionHazardFlag",  # the fault status workflow (T6.13)
    ("get", "/events/device"): "streamDeviceEvents",  # fetch notices over SSE, replacing FCM (plan 0.4)
    ("get", "/events/dashboard"): "streamDashboardEvents",
    ("get", "/config"): "getConfig",  # the caller's effective settings, signed (plan 0.6)
    ("post", "/data-imports"): "createDataImport",  # utility file imports (plan 1.3)
    ("get", "/data-imports"): "listDataImports",
    ("get", "/data-imports/{import_id}"): "getDataImport",
    ("put", "/data-imports/{import_id}/file"): "putDataImportFile",
    ("get", "/assets"): "listAssets",  # the asset register (plan 1.2-1.4)
    ("get", "/assets/coverage"): "getAssetCoverage",
    ("get", "/assets/{asset_id}"): "getAsset",
    ("get", "/assets/{asset_id}/faults"): "listAssetFaults",
    ("get", "/critical-loads"): "listCriticalLoads",  # plan 1.5
    ("get", "/setup/lists/{list_name}"): "getSetupList",  # the setup tool (plan 1.6)
    ("put", "/setup/lists/{list_name}/{code}"): "putSetupListItem",
    ("get", "/setup/materials"): "listMaterials",
    ("put", "/setup/materials/{code}"): "putMaterial",
    ("post", "/setup/materials/upload"): "uploadMaterials",
    ("get", "/setup/templates"): "listTemplates",
    ("get", "/setup/templates/{code}"): "getTemplate",
    ("post", "/setup/templates/{code}"): "saveTemplate",
    ("get", "/setup/catalogue"): "getCatalogue",
    ("get", "/sessions/{sid}/photos"): "listSessionPhotos",
    ("get", "/sessions/{sid}/transcript"): "getSessionTranscript",
    ("post", "/sessions/{sid}/submit"): "submitSession",
    ("put", "/devices/{id}/state"): "putScouterState",
    ("put", "/sessions/{sid}/transcript-correction"): "putTranscriptCorrection",
    ("get", "/sessions/{sid}/transcript-correction"): "getTranscriptCorrection",
    ("get", "/accuracy/reports"): "listAccuracyReports",
    ("post", "/accuracy/reports"): "runAccuracyReport",
    ("get", "/setup/boost-terms"): "listBoostTerms",
    ("put", "/setup/boost-terms/{term}"): "putBoostTerm",
    ("delete", "/setup/boost-terms/{term}"): "deleteBoostTerm",
    ("post", "/crew-alerts"): "createCrewAlert",
    ("get", "/crew-alerts"): "listCrewAlerts",
    ("get", "/crew-alerts/credits"): "getCrewAlertCredits",
    ("get", "/crew-alerts/{aid}"): "getCrewAlert",
    ("post", "/crew-alerts/{aid}/clearance"): "clearCrewAlert",
    ("get", "/users"): "listUsers",
    ("get", "/work-functions"): "listWorkFunctions",
    ("post", "/storm-events"): "createStormEvent",
    ("get", "/storm-events"): "listStormEvents",
    ("get", "/storm-events/{storm_id}"): "getStormEvent",
    ("post", "/storm-events/{storm_id}/closure"): "closeStormEvent",
    ("post", "/crews"): "createCrew",
    ("get", "/crews"): "listCrews",
    ("get", "/crews/mine"): "getMyCrew",
    ("get", "/crews/{crew_id}"): "getCrew",
    ("put", "/crews/{crew_id}/members/{user_id}"): "putCrewMember",
    ("delete", "/crews/{crew_id}/members/{user_id}"): "deleteCrewMember",
    ("post", "/work-orders"): "createWorkOrder",
    ("get", "/work-orders"): "listWorkOrders",
    ("get", "/work-orders/{wo_id}"): "getWorkOrder",
    ("patch", "/work-orders/{wo_id}"): "updateWorkOrder",
    ("get", "/photos"): "listPhotos",
    ("put", "/photos/{photo_id}"): "putPhoto",
    ("get", "/photos/search"): "searchPhotos",
    ("get", "/photos/{photo_id}"): "getPhoto",
    ("get", "/photos/{photo_id}/content"): "getPhotoContent",
    ("post", "/sign-offs"): "createSignOff",
    ("get", "/sign-offs"): "listSignOffs",
    ("get", "/sign-offs/{sign_off_id}"): "getSignOff",
    ("post", "/guides"): "createGuide",
    ("get", "/guides"): "listGuides",
    ("get", "/guides/manifest"): "getGuideManifest",
    ("patch", "/guides/{gid}"): "updateGuide",
    ("put", "/guides/{gid}/file"): "putGuideFile",
    ("get", "/guides/{gid}/versions/{version}/content"): "getGuideContent",
    ("post", "/protocols/ask"): "askProtocols",
    ("get", "/reports/{rid}/protocols"): "getReportProtocols",
    ("post", "/mutual-aid/codes"): "createEnrolmentCode",
    ("get", "/mutual-aid/codes"): "listEnrolmentCodes",
    ("post", "/mutual-aid/codes/{code_id}/revocation"): "revokeEnrolmentCode",
    ("post", "/mutual-aid/enrolments"): "enrolGuest",  # unauthenticated: the code is the credential (plan 3.7)
    ("get", "/mutual-aid/guests"): "listGuests",
    ("post", "/mutual-aid/guests/{user_id}/end"): "endGuest",
    ("get", "/briefing"): "getBriefing",
    ("get", "/queue"): "getQueue",
    ("get", "/attention"): "getAttention",
    ("get", "/digest"): "getDigest",
    ("get", "/digest/draft"): "getDigestDraft",
    ("post", "/digest/draft"): "askDigestDraft",
    ("get", "/search"): "searchReportsAndFaults",
    ("get", "/hazard-flags/{fid}/priority"): "getHazardFlagPriority",
    ("post", "/patrol-zones"): "createPatrolZone",
    ("get", "/patrol-zones"): "listPatrolZones",
    ("get", "/patrol-zones/{zone_id}"): "getPatrolZone",
    ("patch", "/patrol-zones/{zone_id}"): "updatePatrolZone",
    ("get", "/patrol-zones/{zone_id}/coverage"): "getPatrolCoverage",
    ("get", "/reports"): "listReports",
    ("get", "/reports/{rid}"): "getReport",
    ("get", "/sessions/{sid}/audio/{seq}"): "getSessionAudio",
    ("get", "/storm-events/{storm_id}/kpis"): "getStormKpis",
    ("get", "/storm-events/{storm_id}/materials"): "getMaterialRollup",
    ("get", "/fleet"): "getFleetHealth",
    ("get", "/roster"): "getRoster",            # Rscribe T7.13
    ("get", "/roster/stats"): "getRosterStats",
    ("get", "/feed"): "listFeed",                # Rscribe T7.14
    ("post", "/feed-filters"): "createFeedFilter",
    ("get", "/feed-filters"): "listFeedFilters",
    ("get", "/feed-filters/{filter_id}"): "getFeedFilter",
    ("patch", "/feed-filters/{filter_id}"): "updateFeedFilter",
    ("delete", "/feed-filters/{filter_id}"): "deleteFeedFilter",
    ("post", "/messages"): "sendMessage",                       # Rscribe T7.16
    ("get", "/messages"): "listMessages",
    ("get", "/messages/{message_id}"): "getMessage",
    ("post", "/messages/{message_id}/receipts"): "postMessageReceipt",
    ("get", "/devices/{id}/messages"): "listDeviceMessages",
    ("get", "/hazard-flags/{fid}/candidates"): "getFaultCandidates",   # Rscribe T7.19
    ("post", "/reports/{rid}/notify-suggestions"): "suggestNotifications",
    ("get", "/recommendations/{rec_id}"): "getRecommendation",
    ("get", "/hazard-flags/{fid}/links"): "listFaultLinks",
    ("post", "/fault-links"): "createFaultLink",
    ("get", "/fault-links/{link_id}"): "getFaultLink",
    ("post", "/fault-links/{link_id}/confirm"): "confirmFaultLink",
    ("post", "/fault-links/{link_id}/reject"): "rejectFaultLink",
    ("get", "/fault-groups/{group_id}"): "getFaultGroup",
    ("post", "/fault-groups/{group_id}/split"): "splitFaultGroup",
    ("get", "/layers"): "listLayers",
    ("post", "/weather-layers"): "importWeatherLayer",
    ("get", "/weather-layers"): "listWeatherLayers",
    ("get", "/weather-layers/{wx_id}"): "getWeatherLayer",
    ("delete", "/weather-layers/{wx_id}"): "retireWeatherLayer",
    ("get", "/customer-counts"): "listCustomerCounts",
    ("get", "/tiles"): "listTileLayers",
    ("get", "/analysis/hotspots"): "getHotspots",
    ("get", "/analysis/density"): "getFaultDensity",
    ("get", "/analysis/timeline"): "getFaultTimeline",
    ("get", "/tiles/{layer}/{z}/{x}/{y}.mvt"): "getTile",
    ("get", "/basemap.pmtiles"): "getBasemap",
    ("get", "/imagery"): "listImagery",
    ("get", "/weather-pull"): "getWeatherPull",
    ("put", "/weather-pull"): "putWeatherPull",
    ("get", "/public-data"): "getPublicData",
    ("get", "/exports/trails"): "exportTrails",
    ("get", "/reports/{rid}/gpx"): "getReportGpx",
    ("get", "/imagery.pmtiles"): "getNewestImagery",
    ("get", "/imagery/{layer_id}.pmtiles"): "getImagery",
    ("get", "/fault-summaries/areas"): "getFaultSummaryByArea",
    ("post", "/fault-summaries/area"): "getFaultSummaryForPolygon",
    ("get", "/fault-summaries/users"): "getFaultSummaryByUser",
    ("get", "/exports/{layer}"): "exportLayer",
    ("get", "/storm-events/{storm_id}/summary.pdf"): "getStormSummaryPdf",
    ("post", "/gis-keys"): "createGisKey",
    ("get", "/gis-keys"): "listGisKeys",
    ("delete", "/gis-keys/{key_id}"): "revokeGisKey",
    ("get", "/me"): "getMe",
    ("post", "/web-keys"): "registerWebKey",
    ("get", "/web-keys"): "listWebKeys",
    ("delete", "/web-keys/{web_key_id}"): "revokeWebKey",
    ("get", "/ogc"): "getOgcLanding",
    ("get", "/ogc/conformance"): "getOgcConformance",
    ("get", "/ogc/collections"): "listOgcCollections",
    ("get", "/ogc/collections/{collection_id}"): "getOgcCollection",
    ("get", "/ogc/collections/{collection_id}/items"): "getOgcItems",
    ("get", "/ogc/collections/{collection_id}/items/{feature_id}"): "getOgcItem",
    ("get", "/audit/checkpoints"): "listAuditCheckpoints",
    ("get", "/audit/anchors"): "listAuditAnchors",
    ("get", "/audit/anchors/{day}"): "getAuditAnchor",
    ("get", "/audit/events"): "exportAuditEvents",
    ("get", "/work-orders/{wo_id}/evidence-pack"): "getEvidencePack",
    ("post", "/break-glass"): "requestBreakGlass",
    ("get", "/break-glass"): "listBreakGlass",
    ("post", "/break-glass/{grant_id}/decision"): "decideBreakGlass",
    ("post", "/break-glass/{grant_id}/revocation"): "revokeBreakGlass",
    ("get", "/retention"): "getRetention",
    ("get", "/retention/runs/{run_id}"): "getRetentionRun",
    ("put", "/retention/{data_type}"): "setRetentionRule",
    ("get", "/legal-holds"): "listLegalHolds",
    ("post", "/legal-holds"): "createLegalHold",
    ("post", "/legal-holds/{hold_id}/release"): "releaseLegalHold",
    ("post", "/drills"): "createDrill",
    ("get", "/drills"): "listDrills",
    ("get", "/drills/{drill_id}"): "getDrill",
    ("get", "/drills/{drill_id}/script"): "getDrillScript",
    ("get", "/drills/{drill_id}/result"): "getDrillResult",
    ("get", "/licence"): "getLicence",
    ("get", "/devices"): "listDevices",
    ("get", "/devices/{device_id}"): "getDevice",
    ("post", "/devices/{device_id}/revoke"): "revokeDevice",
    ("post", "/devices/wipe-acks"): "postWipeAck",
    ("get", "/app/release"): "getAppRelease",
    ("get", "/app/release.apk"): "getAppReleaseApk",
}

# 12 R5 (+ session create, event parts and the draft, which are part of the same upload; see 13-progress T0.7,
# T3.6 and T5.17; and the phone's metrics, write-only and closed to content, sent by the uploader's worker, T5.18;
# and taking back what the worker trashed, which only deletes the caller's own uploads; and photos, which the
# uploader sends like chunks, plan 3.4).
UPLOAD_ONLY_ALLOWED = {"putSession", "putChunk", "headChunk", "putEvents", "putPartialEvents", "putDraft",
                       "finalizeSession", "cancelSession", "discardSession", "putTrailBatch", "postMetrics",
                       "putPhoto"}


def test_operation_set_is_the_minimum_slice():
    assert {(m, p): op["operationId"] for p, m, op in OPS} == EXPECTED


def test_openapi_document_validates():
    validate_openapi(SPEC, base_uri=SPEC_PATH.as_uri())


# ---- $ref resolution ------------------------------------------------------------------------

_docs: dict[Path, object] = {}


def load(path: Path):
    if path not in _docs:
        text = path.read_text()
        _docs[path] = yaml.safe_load(text) if path.suffix in {".yaml", ".yml"} else json.loads(text)
    return _docs[path]


def pointer(doc, frag: str):
    node = doc
    for raw in [p for p in frag.lstrip("/").split("/") if p] if frag else []:
        key = raw.replace("~1", "/").replace("~0", "~")
        node = node[int(key)] if isinstance(node, list) else node[key]
    return node


def refs(node):
    if isinstance(node, dict):
        if isinstance(node.get("$ref"), str):
            yield node["$ref"]
        for v in node.values():
            yield from refs(v)
    elif isinstance(node, list):
        for v in node:
            yield from refs(v)


def resolve_all(path: Path, seen: set):
    """Resolve every $ref in `path`, then follow refs into the files it points at."""
    if path in seen:
        return
    seen.add(path)
    for ref in refs(load(path)):
        target, frag = urldefrag(ref)
        file = (path.parent / target).resolve() if target else path
        assert file.is_file(), f"{path.name}: {ref} -> missing file {file}"
        try:
            pointer(load(file), frag)
        except (KeyError, IndexError, ValueError) as e:
            raise AssertionError(f"{path.name}: {ref} does not resolve ({e!r})") from None
        resolve_all(file, seen)


def test_every_ref_resolves():
    seen: set = set()
    resolve_all(SPEC_PATH, seen)
    names = {p.name for p in seen}
    # payloads come from the shared schemas, not copies
    assert {"session-manifest.schema.json", "session-open.schema.json", "review-bundle.schema.json",
            "trail-point.schema.json", "session-event.schema.json"} <= names


def test_shared_payloads_are_referenced_not_copied():
    ops = {op["operationId"]: op for _, _, op in OPS}
    body = lambda op, ct="application/json": op["requestBody"]["content"][ct]
    # Session opens at start (start-time subset); the sealed manifest arrives with finalize (T2.4).
    assert body(ops["putSession"])["schema"]["$ref"] == "./session-open.schema.json"
    fin = SPEC["components"]["schemas"]["FinalizeRequest"]
    assert body(ops["finalizeSession"])["schema"]["$ref"] == "#/components/schemas/FinalizeRequest"
    assert fin["properties"]["manifest"]["$ref"] == "./session-manifest.schema.json"
    assert "manifest" in fin["required"]
    assert body(ops["putTrailBatch"], "application/x-ndjson")["x-item-schema"]["$ref"] == "./trail-point.schema.json"
    assert body(ops["putEvents"], "application/x-ndjson")["x-item-schema"]["$ref"] == "./session-event.schema.json"
    result = ops["getSessionResult"]["responses"]["200"]["content"]["application/json"]["schema"]
    assert result["$ref"] == "./review-bundle.schema.json"


# ---- errors ---------------------------------------------------------------------------------

def test_every_error_is_problem_json():
    for path, method, op in OPS:
        for status, resp in op["responses"].items():
            if int(status) < 400 or method == "head":
                continue
            if "$ref" in resp:
                resp = pointer(SPEC, urldefrag(resp["$ref"])[1])
            assert list(resp.get("content", {})) == ["application/problem+json"], f"{method} {path} {status}"


# ---- credentials (12 R5) --------------------------------------------------------------------

def scopes(op):
    sec = op.get("security", SPEC["security"])
    return {s for req in sec for scheme in req.values() for s in scheme}


def test_every_operation_declares_security_explicitly():
    for path, method, op in OPS:
        assert "security" in op, f"{method} {path}: state which credentials are accepted"
        assert scopes(op) <= {"upload", "read"}


def test_read_only_operations_document_the_403_for_upload_only_tokens():
    for path, method, op in OPS:
        if op["security"] == []:
            continue  # unauthenticated (getAttestationChallenge, T5.3; enrolGuest, plan 3.7): no token, so none is refused
        if "upload" not in scopes(op) and method != "head":
            assert "403" in op["responses"], f"{method} {path}: upload-only token gets 403"


def test_upload_only_credential_is_limited_to_uploads():
    accepts_upload = {op["operationId"] for _, _, op in OPS if "upload" in scopes(op)}
    assert accepts_upload == UPLOAD_ONLY_ALLOWED
    for path, method, op in OPS:
        if method == "get":
            assert "upload" not in scopes(op), f"upload-only token must not read: {method} {path}"


# ---- 12 R10: nothing remote can start capture ----------------------------------------------

FORBIDDEN = {
    "start", "starts", "begin", "record", "records", "recording", "capture", "captures", "capturing",
    "listen", "listens", "listening", "mic", "microphone", "unmute", "wake", "arm", "trigger", "remote",
}


def words(text: str) -> set[str]:
    text = re.sub(r"([a-z0-9])([A-Z])", r"\1 \2", text)  # camelCase
    return {w.lower() for w in re.split(r"[^A-Za-z0-9]+", text) if w}


def test_no_operation_can_start_capture():
    for path, method, op in OPS:
        for text in (path, op["operationId"], op.get("summary", ""), *op.get("tags", [])):
            hit = words(text) & FORBIDDEN
            assert not hit, f"{method} {path}: {hit} in {text!r} (12 R10)"


def test_no_server_initiated_channels():
    # Webhooks and callbacks would let the server call into a client; none are allowed.
    assert "webhooks" not in SPEC
    assert "callbacks" not in json.dumps(SPEC)
    for item in SPEC["paths"].values():
        assert not (set(item) & {"servers"}), "per-path servers could point at the phone"


def test_push_messages_only_ask_the_phone_to_fetch():
    """10 §0.8: the one push is `{"t": "sync", "v": "1"}`. Any new field or value needs an R10 review."""
    push = SPEC["components"]["schemas"]["PushMessage"]
    assert push["additionalProperties"] is False
    assert set(push["properties"]) == {"t", "v"}, "push content needs an R10 and 10 §7.4 review"
    assert push["properties"]["t"] == {"const": "sync"}
    assert not words(push["properties"]["t"]["const"]) & FORBIDDEN


def test_stream_events_only_ask_the_client_to_fetch():
    """Plan 0.4: the SSE frames are as closed as the push message. Any new field or value needs an R10 review."""
    ev = SPEC["components"]["schemas"]["StreamEvent"]
    assert ev["additionalProperties"] is False
    # R10 review, Rscribe T7.14: `t: feed` with `item` goes only to the console's dashboard stream, and only
    # when it asks (`feed=1`); a phone's device stream never carries it. The item is data to show, never a
    # command, and the console holds no microphone. The device stream stays fetch-only (events.Stream).
    # R10 review, Rscribe T8.19: `wipe` and `endorsements` ride only on `end` with `device_revoked`. The wipe is
    # a JWS the phone verifies against the org key it pinned; it erases data and keys and can never start the
    # microphone or any capture.
    assert set(ev["properties"]) == {"t", "type", "high", "reason", "item", "wipe", "endorsements"}, \
        "stream content needs an R10 review"
    assert set(ev["properties"]["t"]["enum"]) == {"sync", "ready", "reset", "end", "feed"}
    for values in (ev["properties"]["t"]["enum"], ev["properties"]["type"]["enum"], ev["properties"]["reason"]["enum"]):
        for v in values:
            assert not words(v) & FORBIDDEN, v


def test_no_inline_property_or_enum_mentions_capture():
    def walk(node, where):
        if isinstance(node, dict):
            for key, v in node.items():
                if where.endswith("properties"):
                    assert not words(key) & FORBIDDEN, f"property {key!r} at {where}"
                if key == "enum":
                    for e in v:
                        if isinstance(e, str):
                            assert not words(e) & FORBIDDEN, f"enum value {e!r} at {where}"
                walk(v, f"{where}/{key}")
        elif isinstance(node, list):
            for i, v in enumerate(node):
                walk(v, f"{where}/{i}")
    walk(SPEC["paths"], "paths")
    walk(SPEC["components"], "components")


@pytest.mark.parametrize("bad", ["startRecording", "/devices/{id}/listen", "captureNow", "armMic"])
def test_r10_detector_catches_bad_names(bad):
    assert words(bad) & FORBIDDEN
