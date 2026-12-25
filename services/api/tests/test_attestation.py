"""Key attestation at enrolment (plan 13 T5.3): the verifier on synthetic and recorded chains, then the
enrolment policy over HTTP (refused, admin override, dev flag, the revocation list being unreachable)."""

from __future__ import annotations

import base64
import datetime as dt
import json
import os
import types
from pathlib import Path

import psycopg
import pytest
from cryptography import x509
from cryptography.hazmat.primitives.asymmetric import ec
from fastapi.testclient import TestClient

from fieldvoice_api import admin
from fieldvoice_api.attestation import (
    Attestor,
    Challenges,
    RevocationList,
    StaticRevocationList,
    StatusUnavailable,
    load_roots,
    parse_apps,
    spki,
)
from fieldvoice_api.auth import StaticKeySource
from fieldvoice_api.dpop import _b64u_decode
from fieldvoice_api.main import create_app

from .attest_chain import DIGEST, NOW, PACKAGE, Attest, TestCa
from .conftest import NONCE_SECRET, DpopCaller, DpopKey, jwks, make_settings, registration

FIXTURES = Path(__file__).parent / "fixtures" / "attestation"
SECRET = NONCE_SECRET.encode()


class Clock:
    def __init__(self, t: float) -> None:
        self.t = t

    def __call__(self) -> float:
        return self.t


@pytest.fixture
def ca():
    return TestCa()


@pytest.fixture
def challenges():
    return Challenges(SECRET, ttl=3600, clock=Clock(NOW.timestamp()))


def attestor(ca, challenges, *, revoked=None, allow_software=False, apps=None, now=NOW) -> Attestor:
    return Attestor(challenges=challenges, status=StaticRevocationList(revoked), roots=[ca.root_spki],
                    apps=parse_apps(apps if apps is not None else f"{PACKAGE}:{DIGEST}"),
                    allow_software=allow_software, now=lambda: now)


def device_key():
    k = DpopKey()
    return k.priv.public_key(), k.spki


# ---- the verifier ------------------------------------------------------------------------------

def test_a_hardware_chain_from_a_trusted_root_passes(ca, challenges):
    pub, key = device_key()
    for level, name in ((1, "TrustedEnvironment"), (2, "StrongBox")):
        v = attestor(ca, challenges).verify(ca.chain(pub, Attest(challenges.issue(), level=level)), key)
        assert v.ok and v.code == "ok" and not v.dev_flag, v
        assert (v.security_level, v.root, v.verified_boot_state, v.device_locked) == (name, "google", "Verified", True)
        assert v.packages == [PACKAGE] and v.os_patch_level == 202611
        assert v.summary()["status_list"] == {"source": "static", "entries": 0}, "the verdict names the list it used"


@pytest.mark.parametrize("change, code", [
    (dict(level=0), "software"),
    (dict(packages=("com.example.other",)), "wrong_app"),
    (dict(digests=("cd" * 32,)), "wrong_app"),
    (dict(origin=2), "not_generated"),
    (dict(locked=False), "boot_state"),
    (dict(boot_state=2), "boot_state"),
    (dict(root_of_trust=False), "boot_state"),
])
def test_attested_facts_that_refuse(ca, challenges, change, code):
    pub, key = device_key()
    v = attestor(ca, challenges).verify(ca.chain(pub, Attest(challenges.issue(), **change)), key)
    assert (v.ok, v.code) == (False, code), v


def test_the_app_id_matches_a_package_with_its_own_digest(ca, challenges):
    pub, key = device_key()
    chain = ca.chain(pub, Attest(challenges.issue()))
    # The digest is configured, but for another package.
    assert attestor(ca, challenges, apps=f"com.example.other:{DIGEST},{PACKAGE}:{'cd' * 32}").verify(chain, key).code == "wrong_app"
    assert attestor(ca, challenges, apps="").verify(chain, key).code == "wrong_app"
    assert attestor(ca, challenges, apps=f"{PACKAGE}:{'cd' * 32},{PACKAGE}:{DIGEST.upper()}").verify(chain, key).ok


def test_challenges_must_be_ours_and_fresh(ca, challenges):
    pub, key = device_key()
    good = challenges.issue()
    other_server = Challenges(b"another secret", 3600, clock=challenges.clock).issue()
    tampered = good[:-1] + bytes([good[-1] ^ 1])
    for bad, why in ((b"install-id-as-challenge", "not a challenge from this server"),
                     (other_server, "not a challenge from this server"),
                     (tampered, "not a challenge from this server")):
        v = attestor(ca, challenges).verify(ca.chain(pub, Attest(bad)), key)
        assert (v.code, v.detail) == ("challenge", why)
    late = Challenges(SECRET, 3600, clock=Clock(NOW.timestamp() + 3601))
    assert attestor(ca, late).verify(ca.chain(pub, Attest(good)), key).detail == "challenge expired"
    # A DPoP nonce is keyed from the same secret but never passes as a challenge.
    assert challenges.check(_b64u_decode(__import__("fieldvoice_api.dpop").dpop.Nonces(SECRET, 300, challenges.clock).current())) is not None


def test_the_attested_key_must_be_the_registered_key(ca, challenges):
    pub, _ = device_key()
    _, other = device_key()
    assert attestor(ca, challenges).verify(ca.chain(pub, Attest(challenges.issue())), other).code == "key_mismatch"


def test_revoked_certificates_anywhere_in_the_chain(ca, challenges):
    pub, key = device_key()
    chain = ca.chain(pub, Attest(challenges.issue()), leaf_serial=0xABCDEF)
    for serial in ("abcdef", format(ca.int_serial, "x"), format(ca.root_serial, "X")):
        v = attestor(ca, challenges, revoked={serial: {"status": "REVOKED", "reason": "KEY_COMPROMISE"}}).verify(chain, key)
        assert v.code == "revoked" and "KEY_COMPROMISE" in v.detail
    assert attestor(ca, challenges, revoked={"abcdef": {"status": "SUSPENDED"}}).verify(chain, key).code == "revoked"


def test_chains_that_dont_hold_together(ca, challenges):
    pub, key = device_key()
    att = Attest(challenges.issue())
    stranger = ec.generate_private_key(ec.SECP256R1())
    cases = {
        "missing": [None, []],
        "bad_chain": [["not base64!"], ca.chain(pub, att)[:1], ca.chain(pub, att, leaf_signer=stranger),
                      ca.chain(pub, att, ext_on_intermediate=True), ca.chain(pub, att, include_root=False)],
        "expired": [ca.chain(pub, att, int_not_after=NOW - dt.timedelta(seconds=1))],
        "untrusted_root": [TestCa(name="Somebody Else's Root").chain(pub, att)],
    }
    for code, chains in cases.items():
        for chain in chains:
            assert attestor(ca, challenges).verify(chain, key).code == code, (code, chain)


def test_the_dev_flag_accepts_software_keys_and_unknown_roots_and_says_so(ca, challenges):
    pub, key = device_key()
    soft = Attest(challenges.issue(), level=0, root_of_trust=False)
    v = attestor(ca, challenges, allow_software=True).verify(TestCa(name="Droid Unregistered Device CA").chain(pub, soft), key)
    assert v.ok and v.dev_flag and (v.root, v.security_level) == ("untrusted", "Software")
    # Everything else is still checked.
    for bad in (Attest(challenges.issue(), level=0, packages=("com.example.other",)), Attest(b"x" * 41, level=0)):
        assert not attestor(ca, challenges, allow_software=True).verify(ca.chain(pub, bad), key).ok
    # A real hardware chain isn't marked as passing by the flag.
    assert not attestor(ca, challenges, allow_software=True).verify(ca.chain(pub, Attest(challenges.issue())), key).dev_flag


def test_the_recorded_emulator_chain_passes_only_with_the_dev_flag():
    rec = json.loads((FIXTURES / "emulator-api37.json").read_text())
    leaf = x509.load_der_x509_certificate(base64.b64decode(rec["chain"][0]))
    at = dt.datetime.fromisoformat(rec["recorded_at"])

    class Recorded(Challenges):  # its challenge came from the dev stack's secret, which isn't in the repo
        def check(self, challenge):
            return None if challenge == base64.b64decode(rec["challenge"]) else "not the recorded challenge"

    def make(allow):
        return Attestor(challenges=Recorded(None, 1), status=StaticRevocationList(), apps=parse_apps(rec["apps"]),
                        allow_software=allow, now=lambda: at)

    refused = make(False).verify(rec["chain"], spki(leaf))
    assert (refused.ok, refused.code) == (False, "untrusted_root")
    passed = make(True).verify(rec["chain"], spki(leaf))
    assert passed.ok and passed.dev_flag and passed.security_level == "Software"
    assert passed.packages == [rec["apps"].split(":")[0]]


def test_googles_roots_ship_with_the_api():
    roots = load_roots()
    assert len(roots) == 2  # the RSA root and the ECDSA root of 2026-02-01


def test_the_revocation_list_is_cached_and_survives_a_failed_refresh():
    t, calls = Clock(0), []
    body = json.dumps({"entries": {"ABC": {"status": "REVOKED"}}}).encode()

    def fetch(url):
        calls.append(url)
        if len(calls) > 1:
            raise OSError("network down")
        return body

    rl = RevocationList("https://status.test", ttl=60, max_stale=600, fetch=fetch, clock=t)
    assert rl.entries() == {"abc": {"status": "REVOKED"}}
    t.t = 30
    rl.entries()
    assert len(calls) == 1
    t.t = 120
    assert "abc" in rl.entries()  # refresh failed, last good copy kept
    t.t = 700
    with pytest.raises(StatusUnavailable):
        rl.entries()
    with pytest.raises(StatusUnavailable):
        RevocationList(fetch=lambda _: b"not json").entries()


def test_app_list_parsing():
    assert parse_apps(f" a.b:{'AB:' * 31}AB , a.b:{'cd' * 32}") == {"a.b": {"ab" * 32, "cd" * 32}}
    for bad in ("a.b", f":{'ab' * 32}", "a.b:abcd", f"a.b:{'zz' * 32}"):
        with pytest.raises(ValueError):
            parse_apps(bad)


# ---- enrolment over HTTP -----------------------------------------------------------------------

@pytest.fixture(scope="module")
def test_ca():
    return TestCa()


@pytest.fixture(scope="module")
def status():
    return StaticRevocationList()


@pytest.fixture(scope="module")
def strict(pg, store, test_ca, status):
    """An API that requires attestation, trusting the test root instead of Google's."""
    att = Attestor(challenges=Challenges(SECRET, 3600), status=status, roots=[test_ca.root_spki],
                   apps=parse_apps(f"{PACKAGE}:{DIGEST}"))
    with TestClient(create_app(make_settings(pg, attestation_required=True), store=store,
                               keys=StaticKeySource(jwks()), attestor=att)) as c:
        yield c


def challenge(client) -> bytes:
    r = client.get("/api/v1/devices/attestation-challenge")
    assert r.status_code == 200 and r.headers["cache-control"] == "no-store", r.text
    raw = _b64u_decode(r.json()["challenge"])
    assert len(raw) == 41 and r.json()["expires_in"] == 3600
    return raw


def enrol(caller: DpopCaller, chain: list[str] | None, install_id: str | None = None):
    body = registration(install_id)
    body["public_key_spki"] = base64.b64encode(caller.key.spki).decode()
    if chain is not None:
        body["attestation_chain"] = chain
    return caller.call("POST", "/api/v1/devices", json=body), body["install_id"]


def device_row(superuser, install_id: str):
    return superuser.execute("SELECT id, attestation_status, attestation FROM app.device WHERE install_id = %s",
                             (install_id,)).fetchone()


def test_the_challenge_needs_no_credentials_and_is_fresh_each_time(strict):
    assert challenge(strict) != challenge(strict)


def test_an_attested_key_enrols_and_its_verdict_is_kept(strict, test_ca, superuser):
    caller = DpopCaller(strict, org="C")  # DPoP required: the proof key is the attested key
    chain = test_ca.chain(caller.key.priv.public_key(), Attest(challenge(strict), level=2))
    r, install = enrol(caller, chain)
    assert r.status_code == 201, r.text
    _, status_, att = device_row(superuser, install)
    assert status_ == "verified"
    assert att["chain"] == chain and att["verdict"]["security_level"] == "StrongBox" and att["verdict"]["ok"]
    # The install's repeat is idempotent and isn't judged again (the challenge may have expired since).
    again = caller.call("POST", "/api/v1/devices", json={**registration(install),
                        "public_key_spki": base64.b64encode(caller.key.spki).decode()})
    assert again.status_code == 200 and again.json()["device_id"] == r.json()["device_id"]
    # And the device's key now works for API calls.
    assert caller.call("GET", f"/api/v1/sessions/{'0' * 26}").status_code == 404


@pytest.mark.parametrize("make_chain, reason", [
    (lambda ca, pub, ch: None, "missing"),
    (lambda ca, pub, ch: ca.chain(pub, Attest(ch, level=0)), "software"),
    (lambda ca, pub, ch: ca.chain(pub, Attest(ch, packages=("com.example.repackaged",))), "wrong_app"),
    (lambda ca, pub, ch: ca.chain(pub, Attest(b"\x01" * 41)), "challenge"),
    (lambda ca, pub, ch: TestCa().chain(pub, Attest(ch)), "untrusted_root"),
])
def test_enrolment_without_a_valid_attestation_is_refused(strict, test_ca, superuser, make_chain, reason):
    caller = DpopCaller(strict)
    r, install = enrol(caller, make_chain(test_ca, caller.key.priv.public_key(), challenge(strict)))
    assert r.status_code == 403, r.text
    body = r.json()
    assert (body["code"], body["reason"], body["install_id"]) == ("attestation_failed", reason, install)
    assert "allow-unattested" in body["detail"]
    assert device_row(superuser, install) is None


def test_a_revoked_chain_is_refused(strict, test_ca, status):
    caller = DpopCaller(strict)
    status._entries["7777"] = {"status": "REVOKED", "reason": "KEY_COMPROMISE"}
    try:
        r, _ = enrol(caller, test_ca.chain(caller.key.priv.public_key(), Attest(challenge(strict)), leaf_serial=0x7777))
    finally:
        del status._entries["7777"]
    assert (r.status_code, r.json()["reason"]) == (403, "revoked")


def test_an_admin_override_lets_one_install_enrol_once_and_is_logged(strict, pg, superuser, caplog):
    caller = DpopCaller(strict)
    refused, install = enrol(caller, None)
    assert refused.status_code == 403
    admin.allow_unattested("org-a", install, "Pixel 3 with an expired batch certificate", granted_by="ops-admin",
                           url=pg["migrate"])
    with caplog.at_level("WARNING", logger="fieldvoice_api.devices"):
        r, _ = enrol(caller, None, install)
    assert r.status_code == 201, r.text
    assert any("ops-admin" in m and "expired batch" in m and "missing" in m for m in caplog.messages)
    device_id, status_, att = device_row(superuser, install)
    assert status_ == "override" and att["verdict"]["code"] == "missing"
    o = superuser.execute("SELECT granted_by, used_at, device_id FROM app.attestation_override WHERE install_id = %s",
                          (install,)).fetchone()
    assert o[0] == "ops-admin" and o[1] is not None and o[2] == device_id
    with pytest.raises(SystemExit, match="already used"):
        admin.allow_unattested("org-a", install, "again", url=pg["migrate"])


def test_an_override_is_for_its_own_org_and_install(strict, pg):
    caller = DpopCaller(strict, org="B")
    _, install = enrol(caller, None)
    admin.allow_unattested("org-a", install, "wrong org", url=pg["migrate"])
    r, _ = enrol(caller, None, install)
    assert (r.status_code, r.json()["code"]) == (403, "attestation_failed")
    with pytest.raises(SystemExit, match="no org"):
        admin.allow_unattested("org-nope", install, "x", url=pg["migrate"])


def test_an_override_isnt_spent_by_a_refused_enrolment(strict, pg, superuser):
    caller = DpopCaller(strict)
    _, install = enrol(caller, None)
    admin.allow_unattested("org-a", install, "field replacement", url=pg["migrate"])
    other = DpopKey()  # the registered key isn't the proof's key: refused, and the override stays unused
    body = {**registration(install), "public_key_spki": base64.b64encode(other.spki).decode()}
    assert caller.call("POST", "/api/v1/devices", json=body).json()["code"] == "device_key_mismatch"
    assert superuser.execute("SELECT used_at FROM app.attestation_override WHERE install_id = %s",
                             (install,)).fetchone()[0] is None


def test_the_override_table_is_tenant_isolated(pg):
    with psycopg.connect(pg["app"]) as conn:
        conn.execute("SELECT set_config('app.org_id', %s, false)", (pg["orgs"]["B"],))
        rows = conn.execute("SELECT org_id FROM app.attestation_override").fetchall()
        assert all(str(r[0]) == pg["orgs"]["B"] for r in rows)
        with pytest.raises(psycopg.errors.InsufficientPrivilege):
            conn.execute("INSERT INTO app.attestation_override (org_id, install_id, reason, granted_by) "
                         "VALUES (%s, 'x', 'self-service', 'me')", (pg["orgs"]["B"],))


def test_an_unreachable_revocation_list_is_a_retryable_503(pg, store, test_ca):
    att = Attestor(challenges=Challenges(SECRET, 3600), roots=[test_ca.root_spki], apps=parse_apps(f"{PACKAGE}:{DIGEST}"),
                   status=RevocationList(fetch=lambda _: (_ for _ in ()).throw(OSError("no route"))))
    with TestClient(create_app(make_settings(pg, attestation_required=True), store=store,
                               keys=StaticKeySource(jwks()), attestor=att)) as c:
        caller = DpopCaller(c)
        r, install = enrol(caller, test_ca.chain(caller.key.priv.public_key(), Attest(challenge(c))))
    assert r.status_code == 503 and r.json()["code"] == "dependency_unavailable" and "retry-after" in r.headers


def test_when_attestation_isnt_required_a_failure_is_recorded_not_refused(client, superuser):
    caller = DpopCaller(client)
    r, install = enrol(caller, None)
    assert r.status_code == 201
    _, status_, att = device_row(superuser, install)
    assert status_ == "failed" and att == {"verdict": {"ok": False, "code": "missing", "detail": "no attestation_chain"}}


def test_the_status_list_comes_from_an_imported_file_or_is_off(tmp_path, caplog):
    """No outbound calls by default (plan §1 C): Google's list is a file an admin copies in, re-read when
    the cache expires; with no file and no explicit URL, revocation checking is off and says so."""
    from fieldvoice_api.attestation import ImportedRevocationList, StaticRevocationList, revocation_list
    from fieldvoice_api.settings import Settings

    assert Settings(receipt_key_secret="x").attestation_status_url is None
    path = tmp_path / "status.json"
    path.write_text(json.dumps({"entries": {"ABC123": {"status": "REVOKED"}}}))
    rl = revocation_list(str(path), None)
    assert isinstance(rl, ImportedRevocationList)
    assert rl.entries() == {"abc123": {"status": "REVOKED"}}
    with caplog.at_level("WARNING"):
        off = revocation_list(None, None)
    assert isinstance(off, StaticRevocationList) and off.entries() == {}
    assert off.describe() == {"source": "off"}
    assert "revocation checking is off" in caplog.text


def test_an_imported_list_is_aged_from_its_listing_and_reread_when_it_changes(tmp_path, caplog):
    """T8.12: the age is when Google listed it (the import's meta), not when the api last read it; a new import
    is picked up without a restart; past 30 days it is still used, and every verdict says it is stale."""
    from fieldvoice_api.attestation import ImportedRevocationList

    path = tmp_path / "attestation-status.json"
    clock = types.SimpleNamespace(t=dt.datetime(2026, 12, 23, tzinfo=dt.UTC).timestamp())
    rl = ImportedRevocationList(str(path), clock=lambda: clock.t)
    # Nothing imported yet: checking is off, said once, and enrolment goes on (no 503).
    with caplog.at_level("WARNING"):
        assert rl.entries() == {} and rl.entries() == {}
    assert rl.describe() == {"source": "off"}
    assert caplog.text.count("birdseye attestation import") == 1

    path.write_text(json.dumps({"entries": {"AA": {"status": "REVOKED"}}}))
    (tmp_path / "attestation-status.json.meta.json").write_text(json.dumps({"listed_at": "2026-12-20T00:00:00+00:00"}))
    assert rl.entries() == {"aa": {"status": "REVOKED"}}
    assert rl.describe() == {"source": "import", "age_days": 3.0, "entries": 1}

    # Forty days on and never re-imported: still used, flagged stale, logged.
    clock.t += 37 * 86400
    with caplog.at_level("WARNING"):
        assert "aa" in rl.entries()
    assert rl.describe()["stale"] is True and rl.describe()["age_days"] == 40.0
    assert "days old" in caplog.text

    # A new import replaces it at once (size and mtime changed).
    path.write_text(json.dumps({"entries": {"AA": {"status": "REVOKED"}, "BB": {"status": "SUSPENDED"}}}))
    (tmp_path / "attestation-status.json.meta.json").write_text(json.dumps({"listed_at": "2027-01-29T00:00:00+00:00"}))
    assert set(rl.entries()) == {"aa", "bb"}
    assert "stale" not in rl.describe()

    # A broken file keeps the last good copy; with no good copy ever, enrolment can't finish (503).
    path.write_text("not json")
    assert set(rl.entries()) == {"aa", "bb"}
    with pytest.raises(StatusUnavailable):
        ImportedRevocationList(str(path)).entries()

    # Without the meta, the file's own time is the listing.
    bare = tmp_path / "bare.json"
    bare.write_text(json.dumps({"entries": {}}))
    os.utime(bare, (clock.t - 2 * 86400, clock.t - 2 * 86400))
    plain = ImportedRevocationList(str(bare), clock=lambda: clock.t)
    plain.entries()
    assert plain.describe()["age_days"] == 2.0
