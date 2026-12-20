"""The offline licence (plan 6.6): Ed25519-signed JSON checked on the appliance; expiry shows a banner and never
locks anything. Keys and licences here are made by the test; the licensee is synthetic."""

from __future__ import annotations

import json
from datetime import date, timedelta

import pytest
from fastapi.testclient import TestClient

from fieldvoice_api import admin, licence
from fieldvoice_api.auth import StaticKeySource
from fieldvoice_api.main import create_app

from .conftest import Caller, jwks, make_settings

TODAY = date(2026, 12, 19)


def body(**kw) -> dict:
    return {"version": 1, "id": "lic_0123456789ab", "licensee": "Synthetic Electric Co-op", "issued_at": "2026-01-01",
            "expires_at": "2027-12-31", "install_id": None, "features": ["voice", "gis"], "users": 250, **kw}


@pytest.fixture(scope="module")
def vendor(tmp_path_factory):
    """A vendor key made with the CLI: (key.pem, keys.jwks)."""
    d = tmp_path_factory.mktemp("vendor")
    assert admin.main(["licence-keygen", str(d / "key.pem"), str(d / "keys.json")]) == 0
    return d / "key.pem", d / "keys.json"


def signed(vendor, **kw) -> bytes:
    return json.dumps(licence.sign(vendor[0], body(**kw))).encode()


def state(vendor, raw, install_id=None, today=TODAY) -> licence.Status:
    return licence.status(raw, licence.load_keys(vendor[1]), install_id, today)


def test_a_good_licence_is_valid_with_no_banner(vendor):
    s = state(vendor, signed(vendor))
    assert (s.state, s.days_left, licence.banner(s)) == ("valid", 377, None)
    assert s.render()["locked"] is False and s.render()["licensee"] == "Synthetic Electric Co-op"


@pytest.mark.parametrize("expires,want,level", [("2027-01-18", "expiring", "info"), ("2026-12-19", "expiring", "info"),
                                                ("2026-12-18", "expired", "warning")])
def test_expiry_only_changes_the_banner(vendor, expires, want, level):
    s = state(vendor, signed(vendor, expires_at=expires))
    assert s.state == want and licence.banner(s)["level"] == level
    assert s.render()["locked"] is False


def test_untrusted_or_altered_licences_are_invalid(vendor, tmp_path):
    raw = signed(vendor)
    doc = json.loads(raw)
    doc["licence"]["users"] = 10_000
    assert state(vendor, json.dumps(doc).encode()).reason == "the licence's signature is bad"
    # Another vendor key: not in this appliance's key file.
    assert admin.main(["licence-keygen", str(tmp_path / "k.pem"), str(tmp_path / "k.json")]) == 0
    other = json.dumps(licence.sign(tmp_path / "k.pem", body())).encode()
    assert "doesn't trust" in state(vendor, other).reason
    assert state(vendor, b"not json").state == "invalid"
    assert "no licence keys" in licence.status(raw, {}, None, TODAY).reason
    assert state(vendor, None).state == "missing"
    for s in (state(vendor, other), state(vendor, None)):
        assert licence.banner(s)["level"] == "warning" and "keeps working" in licence.banner(s)["message"]


def test_a_bound_licence_is_good_only_on_its_appliance(vendor):
    raw = signed(vendor, install_id="ins-synthetic-1")
    assert state(vendor, raw, "ins-synthetic-1").state == "valid"
    assert state(vendor, raw, "ins-synthetic-2").state == "other_install"
    assert state(vendor, raw, None).state == "other_install"


def test_the_vendor_tool_refuses_a_malformed_body(vendor, tmp_path):
    for bad in (body(expires_at="2025-01-01"), body(id="L1"), body(users=0), {**body(), "extra": 1}):
        with pytest.raises(licence.LicenceError):
            licence.sign(vendor[0], bad)
    (tmp_path / "b.json").write_text(json.dumps(body(version=2)))
    assert admin.main(["licence-sign", str(vendor[0]), str(tmp_path / "b.json"), str(tmp_path / "o.json")]) == 1


def test_cli_signs_and_checks(vendor, tmp_path, monkeypatch, capsys):
    (tmp_path / "body.json").write_text(json.dumps(body(expires_at=str(date.today() + timedelta(days=400)))))
    out = tmp_path / "licence.json"
    assert admin.main(["licence-sign", str(vendor[0]), str(tmp_path / "body.json"), str(out)]) == 0
    monkeypatch.setenv("FV_LICENCE_KEYS_FILE", str(vendor[1]))
    capsys.readouterr()
    assert admin.main(["licence-check", str(out)]) == 0
    assert json.loads(capsys.readouterr().out)["state"] == "valid"
    assert admin.main(["licence-check", str(tmp_path / "absent.json")]) == 1
    assert json.loads(capsys.readouterr().out)["state"] == "missing"


def test_an_expired_licence_shows_a_banner_and_locks_nothing(pg, store, pushes, vendor, tmp_path):
    lic = tmp_path / "licence.json"
    lic.write_bytes(signed(vendor, issued_at="2024-01-01", expires_at="2025-01-01"))
    settings = make_settings(pg, licence_file=str(lic), licence_keys_file=str(vendor[1]))
    with TestClient(create_app(settings, store=store, keys=StaticKeySource(jwks()), push=pushes)) as client:
        worker = Caller(client)
        r = client.get("/api/v1/licence", headers=worker.read)
        assert r.status_code == 200, r.text
        got = r.json()
        assert (got["state"], got["locked"], got["banner"]["level"]) == ("expired", False, "warning")
        assert got["days_left"] < 0
        # Everything else still works for everyone.
        assert client.get("/api/v1/config", headers=worker.read).status_code == 200
        assert client.get("/api/v1/storm-events", headers=worker.read).status_code == 200
        # A new licence is picked up without a restart.
        lic.write_bytes(signed(vendor, expires_at=str(date.today() + timedelta(days=400))))
        got = client.get("/api/v1/licence", headers=worker.read).json()
        assert (got["state"], got["banner"]) == ("valid", None)
        assert client.get("/api/v1/licence").status_code == 401
