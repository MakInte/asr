"""Layered org configuration (plan phase 0.6, config.py, migration 0019)."""

from __future__ import annotations

import json
import re
import uuid
from pathlib import Path

import pytest

from fieldvoice_api import admin, config
from fieldvoice_api.config import SETTINGS, ConfigError, merge, validate
from fieldvoice_api.signing import RECEIPT_TYP, SignatureError, b64u, b64u_decode, public_key_of, verify_jws

from .conftest import Caller

# 12 R10, as schemas/tests/test_openapi.py words it: no setting may name capture.
FORBIDDEN = {"start", "starts", "begin", "record", "records", "recording", "capture", "captures", "capturing",
             "listen", "listens", "listening", "mic", "microphone", "unmute", "wake", "arm", "trigger", "remote"}


# ---- merging ---------------------------------------------------------------------------------


def test_no_layer_can_name_a_setting_that_captures():
    for name, s in SETTINGS.items():
        words = set(re.split(r"[^a-z0-9]+", name.lower()))
        assert not words & FORBIDDEN, name
    with pytest.raises(ConfigError, match="unknown setting"):
        validate({"start_recording_remotely": True})


@pytest.mark.parametrize("bad", [{"alert_radius_mi": "10"}, {"alert_radius_mi": True}, {"alert_radius_mi": 0},
                                 {"trail_interval_s": 7.5}, {"after_photo_required": 1}, {"nope": 1}, []])
def test_validate_refuses_bad_values(bad):
    with pytest.raises(ConfigError):
        validate(bad)


def test_platform_defaults_apply_and_the_tenant_may_change_them():
    eff = merge([])
    assert eff.settings["alert_radius_mi"] == 10.0 and eff.sources["alert_radius_mi"] == "platform"
    eff = merge([("tenant", {"nearby_crews_enabled": True, "after_photo_required": False, "alert_radius_mi": 4})])
    assert eff.settings["nearby_crews_enabled"] is True and eff.settings["after_photo_required"] is False
    assert eff.sources["alert_radius_mi"] == "tenant" and eff.ignored == []


def test_lower_layers_tighten_but_never_loosen():
    eff = merge([("tenant", {"after_photo_required": True, "nearby_crews_enabled": False, "guest_access_hours": 48,
                             "alert_radius_mi": 10}),
                 ("work_function:line", {"after_photo_required": False, "guest_access_hours": 24}),
                 ("user:u", {"nearby_crews_enabled": True, "guest_access_hours": 96, "alert_radius_mi": 25}),
                 ("device:d", {"alert_radius_mi": 3})])
    assert eff.settings == {**eff.settings, "after_photo_required": True, "nearby_crews_enabled": False,
                            "guest_access_hours": 24, "alert_radius_mi": 3}
    assert eff.sources["guest_access_hours"] == "work_function:line" and eff.sources["alert_radius_mi"] == "device:d"
    assert {(i["layer"], i["setting"]) for i in eff.ignored} == {
        ("work_function:line", "after_photo_required"), ("user:u", "nearby_crews_enabled"),
        ("user:u", "guest_access_hours")}


def test_check_layer_names_what_would_be_loosened():
    above = merge([("tenant", {"after_photo_required": True})])
    with pytest.raises(ConfigError) as e:
        config.check_layer(above, "user", {"after_photo_required": False})
    assert e.value.errors == [{"pointer": "/settings/after_photo_required", "message": "would loosen tenant's true"}]
    config.check_layer(above, "user", {"after_photo_required": True, "alert_radius_mi": 50})


# ---- signed layer files ----------------------------------------------------------------------


@pytest.fixture(scope="module")
def org_f(pg):
    org = admin.seed_org("org-f", "Org F", "kc-org-f", url=pg["migrate"])
    admin.require_dpop("org-f", False, url=pg["migrate"])
    return org


@pytest.fixture(scope="module")
def signer(org_f, pg, tmp_path_factory):
    pem = str(tmp_path_factory.mktemp("keys") / "config.pem")
    made = admin.config_keygen(pem)
    assert admin.add_config_key("org-f", json.dumps(made), url=pg["migrate"]) == made["kid"]

    def sign(layer: str, scope: str, version: int, settings: dict, slug: str = "org-f") -> str:
        return admin.config_sign(pem, slug, layer, scope, version, settings, url=pg["migrate"])

    return sign


VERSION = iter(range(1, 10_000))


def test_a_signed_tenant_layer_imports_and_an_old_version_cannot_be_replayed(pg, signer):
    v1, v2 = next(VERSION) + 100, next(VERSION) + 100
    first = signer("tenant", "", v1, {"alert_radius_mi": 7})
    assert admin.config_import("org-f", first, url=pg["migrate"])["version"] == v1
    assert admin.config_import("org-f", signer("tenant", "", v2, {"alert_radius_mi": 8}), url=pg["migrate"])
    with pytest.raises(ConfigError, match="newer than"):
        admin.config_import("org-f", first, url=pg["migrate"])  # replaying the older file


def tamper(compact: str, **changes) -> str:
    h, p, s = compact.split(".")
    doc = json.loads(b64u_decode(p))
    doc.update(changes)
    return f"{h}.{b64u(json.dumps(doc).encode())}.{s}"


def test_signature_rejections(pg, signer, tmp_path):
    good = signer("tenant", "", 9000, {"alert_radius_mi": 7})
    with pytest.raises(SignatureError, match="does not verify"):
        admin.config_import("org-f", tamper(good, settings={"alert_radius_mi": 99}), url=pg["migrate"])
    with pytest.raises(SignatureError, match="not a compact JWS"):
        admin.config_import("org-f", "not-a-jws", url=pg["migrate"])
    stranger = admin.config_keygen(str(tmp_path / "stranger.pem"))  # never registered
    foreign = admin.config_sign(str(tmp_path / "stranger.pem"), "org-f", "tenant", "", 9001, {}, url=pg["migrate"])
    with pytest.raises(SignatureError, match="not registered"):
        admin.config_import("org-f", foreign, url=pg["migrate"])
    # The same file signed for org-f can't be imported into another org: it names org-f inside.
    admin.add_config_key("org-a", json.dumps(stranger), url=pg["migrate"])
    with pytest.raises(SignatureError, match="another organization"):
        admin.config_import("org-a", foreign, url=pg["migrate"])
    # alg none, or a header that isn't ES256, never gets as far as a key
    h = b64u(json.dumps({"alg": "none", "typ": config.CONFIG_TYP, "kid": stranger["kid"]}).encode())
    with pytest.raises(SignatureError):
        admin.config_import("org-a", f"{h}.{good.split('.')[1]}.", url=pg["migrate"])


def test_a_revoked_key_signs_nothing_more(pg, signer, superuser, tmp_path):
    made = admin.config_keygen(str(tmp_path / "old.pem"))
    admin.add_config_key("org-f", json.dumps(made), url=pg["migrate"])
    superuser.execute("UPDATE app.config_key SET revoked_at = now() WHERE kid = %s", (made["kid"],))
    old = admin.config_sign(str(tmp_path / "old.pem"), "org-f", "tenant", "", 9500, {}, url=pg["migrate"])
    with pytest.raises(SignatureError, match="revoked"):
        admin.config_import("org-f", old, url=pg["migrate"])


def test_a_lower_layer_that_loosens_is_refused_at_import(pg, signer):
    admin.add_work_function("org-f", "line", "Line crew", url=pg["migrate"])
    admin.config_import("org-f", signer("tenant", "", 9600, {"after_photo_required": True}), url=pg["migrate"])
    with pytest.raises(ConfigError, match="would loosen"):
        admin.config_import("org-f", signer("work_function", "line", 1, {"after_photo_required": False}),
                            url=pg["migrate"])
    with pytest.raises(ConfigError, match="no such work function"):
        admin.config_import("org-f", signer("work_function", "veg", 1, {}), url=pg["migrate"])
    with pytest.raises(ConfigError, match="scope"):
        admin.config_import("org-f", signer("tenant", "x", 9601, {}), url=pg["migrate"])


# ---- the api ---------------------------------------------------------------------------------


def test_the_phone_gets_its_effective_settings_signed_by_the_key_it_pinned(client, pg, signer):
    worker = Caller(client, org="F")
    worker.enrol()
    admin.add_work_function("org-f", "line", "Line crew", url=pg["migrate"])
    admin.set_access("org-f", worker.sub, ["line"], None, url=pg["migrate"])
    admin.config_import("org-f", signer("tenant", "", 9700, {"after_photo_required": True, "alert_radius_mi": 6,
                                                            "duplicate_distance_ft": 150}), url=pg["migrate"])
    admin.config_import("org-f", signer("work_function", "line", 9700, {"trail_interval_s": 15}), url=pg["migrate"])
    r = client.get("/api/v1/config", headers=worker.read)
    assert r.status_code == 200, r.text
    body = r.json()
    assert body["settings"]["alert_radius_mi"] == 6 and body["sources"]["alert_radius_mi"] == "tenant"
    assert body["settings"]["trail_interval_s"] == 15 and body["sources"]["trail_interval_s"] == "work_function:line"
    assert body["sources"]["nearby_radius_mi"] == "platform"
    header, payload = verify_jws(public_key_of(worker.receipt_key["jwk"]), body["jws"], config.EFFECTIVE_TYP)
    assert header["kid"] == worker.receipt_key["kid"]
    assert json.loads(payload) == {k: body[k] for k in ("org_id", "user_id", "device_id", "issued_at", "settings")}
    with pytest.raises(SignatureError):  # a receipt-typed signature is not a config signature, and vice versa
        verify_jws(public_key_of(worker.receipt_key["jwk"]), body["jws"], RECEIPT_TYP)


def test_the_duplicate_distance_follows_the_org_setting(client, pg, signer):
    """Decision 2 of the plan: the 150 ft default is an org setting, and the fault check uses it."""
    worker = Caller(client, org="F")
    lon = -70.0 - uuid.uuid4().int % 1000 / 10_000
    east = lon + 60 / 111_320 / 0.78  # about 60 m east at 38.6° N

    def file(x):
        return client.post("/api/v1/hazard-flags", headers=worker.read, json={
            "hazard_type": "cross_arm", "severity": "low", "point": {"type": "Point", "coordinates": [x, 38.6]}})

    admin.config_import("org-f", signer("tenant", "", 9800, {"duplicate_distance_ft": 150}), url=pg["migrate"])
    assert file(lon).status_code == 201
    assert file(east).status_code == 201  # 60 m is past 150 ft (45.7 m)
    admin.config_import("org-f", signer("tenant", "", 9801, {"duplicate_distance_ft": 400}), url=pg["migrate"])
    r = file(east + 10 / 111_320)
    assert r.status_code == 409 and "400 ft" in r.json()["detail"]


def test_the_admin_cli_refuses_without_a_traceback(pg, signer, tmp_path, capsys, monkeypatch):
    monkeypatch.setenv("FV_MIGRATE_DATABASE_URL", pg["migrate"])
    f = tmp_path / "bad.jws"
    f.write_text("nope")
    assert admin.main(["config-import", "org-f", str(f)]) == 1
    assert "refused" in capsys.readouterr().err


def test_layer_files_never_carry_unknown_keys(pg, signer):
    with pytest.raises(ConfigError):
        signer("tenant", "", 9900, {"start_listening": True})
    assert Path(config.__file__).read_text().count("SETTINGS: dict[str, Setting]") == 1
