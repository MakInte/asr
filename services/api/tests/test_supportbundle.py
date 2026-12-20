"""The support bundle (plan 6.5): secret-stripped config, counts, scrubbed logs; fields tagged pii, location or
audio_ref are dropped; nothing is written before the operator has seen it. All names and values synthetic."""

from __future__ import annotations

import json
import zipfile
from collections import Counter

import pytest

from fieldvoice_api import admin, supportbundle
from fieldvoice_api.settings import Settings

# Values that must never reach a bundle.
SECRETS = ("s3cr3t-content", "hunter2", "minio-secret", "kc-guest-secret")
PERSONAL = ("jane.doe@example.com", "555-867-5309", "Jane Doe", "47.61234", "-122.33456",
            "org/00000000-0000-4000-8000-000000000001/s/ses_1/chunk-3", "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxIn0.c2ln")

LOG = "\n".join([
    "2026-12-19T10:00:00Z INFO push to token abc (priority high)",
    "2026-12-19T10:00:01Z WARNING mail to jane.doe@example.com failed; call 555-867-5309",
    "2026-12-19T10:00:02Z INFO fault at 47.61234, -122.33456 filed; POINT(-122.33456 47.61234)",
    "2026-12-19T10:00:03Z INFO fetched org/00000000-0000-4000-8000-000000000001/s/ses_1/chunk-3",
    "2026-12-19T10:00:04Z DEBUG Authorization: Bearer eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxIn0.c2ln",
    json.dumps({"ts": "2026-12-19T10:00:05Z", "msg": "report saved", "display_name": "Jane Doe",
                "point": {"type": "Point", "coordinates": [-122.33456, 47.61234]}, "queue": "stt",
                "object_key": "org/00000000-0000-4000-8000-000000000001/s/ses_1/chunk-3"}),
    json.dumps({"log": "user jane.doe@example.com signed in\n", "stream": "stderr", "time": "2026-12-19T10:00:06Z"}),
])


def test_tagged_fields_are_dropped_at_any_depth():
    counts = Counter()
    got = supportbundle.strip({"queue": "stt", "rows": [{"user_id": "u1", "lat": 1.0, "n": 3,
                                                          "detail": {"clip": "a.wav", "kind": "x"}}]}, counts)
    assert got == {"queue": "stt", "rows": [{"n": 3, "detail": {"kind": "x"}}]}
    assert counts == {"pii": 1, "location": 1, "audio_ref": 1}


def test_log_lines_are_scrubbed_by_field_and_by_pattern():
    counts = Counter()
    lines = [supportbundle.scrub_line(x, counts) for x in LOG.splitlines()]
    text = "\n".join(lines)
    for v in PERSONAL:
        assert v not in text, v
    assert lines[0].endswith("push to token abc (priority high)")       # nothing to scrub: unchanged
    assert "[email]" in lines[1] and "[phone]" in lines[1]
    assert "[coordinates]" in lines[2] and "[geometry]" in lines[2]
    assert "[object]" in lines[3] and "Bearer [token]" in lines[4]
    assert json.loads(lines[5]) == {"ts": "2026-12-19T10:00:05Z", "msg": "report saved", "queue": "stt"}
    assert json.loads(lines[6])["log"] == "user [email] signed in\n"
    assert counts["pii"] >= 5 and counts["location"] >= 3 and counts["audio_ref"] >= 2


def test_config_and_env_files_lose_their_secrets():
    s = Settings(content_key_secret="s3cr3t-content", database_url="postgresql://fv_app:hunter2@db:5432/fieldvoice",
                 s3_secret_access_key="minio-secret", kc_guest_client_secret=None)
    cfg = supportbundle.strip_config(s.model_dump())
    assert cfg["content_key_secret"] == "[set]" and cfg["kc_guest_client_secret"] is None
    assert cfg["database_url"] == "postgresql://fv_app:[removed]@db:5432/fieldvoice"
    assert cfg["licence_keys_file"] is None and cfg["step_up_max_age_s"] == 300     # not secrets: kept
    env = supportbundle.strip_env("# comment\nFV_KC_GUEST_CLIENT_SECRET=kc-guest-secret\nPOSTGRES_PASSWORD=hunter2\n"
                                  "FV_DATABASE_URL='postgresql://u:hunter2@db/fv'\nFV_PIPELINE=true\n"
                                  "not an assignment\n")
    assert env == ("# comment\nFV_KC_GUEST_CLIENT_SECRET=[set]\nPOSTGRES_PASSWORD=[set]\n"
                   "FV_DATABASE_URL=postgresql://u:[removed]@db/fv\nFV_PIPELINE=true\n[removed]\n")


@pytest.fixture
def inputs(tmp_path, monkeypatch, pg):
    logs = tmp_path / "logs"
    logs.mkdir()
    (logs / "api.log").write_text(LOG + "\n")
    env = tmp_path / ".env"
    env.write_text("FV_CONTENT_KEY_SECRET=s3cr3t-content\nFV_S3_SECRET_ACCESS_KEY=minio-secret\nFV_PIPELINE=true\n")
    monkeypatch.setenv("FV_MIGRATE_DATABASE_URL", pg["migrate"])
    monkeypatch.setenv("FV_CONTENT_KEY_SECRET", "s3cr3t-content")
    monkeypatch.setenv("FV_DATABASE_URL", "postgresql://fv_app:hunter2@db:5432/fieldvoice")
    monkeypatch.setenv("FV_SMTP_FROM", "jane.doe@example.com")
    return logs, env


def test_the_bundle_is_shown_first_and_written_only_when_confirmed(inputs, tmp_path, capsys):
    logs, env = inputs
    out = tmp_path / "bundle.zip"
    args = [str(out), "--logs", str(logs), "--env", str(env)]
    assert admin.support_bundle_cli(args, ask=lambda _: "n") == 1
    shown = capsys.readouterr().out
    assert not out.exists() and "nothing has been written yet" in shown and "nothing written" in shown
    for name in ("versions.json", "config.json", "metrics.json", "env/.env", "logs/api.log"):
        assert name in shown
    for v in SECRETS + PERSONAL:
        assert v not in shown, v

    assert admin.support_bundle_cli(args, ask=lambda _: "y") == 0
    with zipfile.ZipFile(out) as z:
        names = set(z.namelist())
        everything = b"".join(z.read(n) for n in names)
        manifest = json.loads(z.read("MANIFEST.json"))
        versions = json.loads(z.read("versions.json"))
        metrics = json.loads(z.read("metrics.json"))
    assert names == {"MANIFEST.json", "versions.json", "config.json", "metrics.json", "env/.env", "logs/api.log"}
    for v in SECRETS + PERSONAL:
        assert v.encode() not in everything, v
    assert set(manifest["files"]) == names - {"MANIFEST.json"}
    assert manifest["dropped"]["pii"] > 0 and manifest["dropped"]["location"] > 0
    db = versions["database"]
    assert db["server_version"].startswith("18") and db["postgis"].startswith("3.")
    assert db["schema_revision"].startswith("00") and db["geography_overlaps_leakproof"] is True
    assert versions["packages"]["fieldvoice-api"]
    assert isinstance(metrics["jobs"], list) and isinstance(metrics["sessions_last_day"], list)
    # Never overwrites.
    assert admin.support_bundle_cli(args + ["--yes"]) == 1


def test_a_bundle_is_still_made_when_the_database_is_down(tmp_path, monkeypatch):
    monkeypatch.setenv("FV_MIGRATE_DATABASE_URL", "postgresql://nobody@127.0.0.1:1/none?connect_timeout=2")
    out = tmp_path / "b.zip"
    assert admin.support_bundle_cli([str(out), "--yes"]) == 0
    with zipfile.ZipFile(out) as z:
        m = json.loads(z.read("MANIFEST.json"))
        assert "metrics.json" not in z.namelist()
    assert m["notes"][0].startswith("database unreachable")
