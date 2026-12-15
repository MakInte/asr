"""DPoP at the API (plan 13 T5.2): each device's key thumbprint, to match proofs against enrolment.

`app.device.jkt` is the RFC 7638 thumbprint of the enrolled SPKI, generated from `public_key` so it can't
drift from it and existing rows get it without a backfill. Only an uncompressed P-256 SPKI (91 bytes, the
form Android Keystore produces) has one; anything else is NULL and can't be used with DPoP.

Revision ID: 0003
Revises: 0002
"""

from alembic import op

revision = "0003"
down_revision = "0002"
branch_labels = None
depends_on = None

SQL = r"""
CREATE FUNCTION app.b64url(b bytea) RETURNS text
  LANGUAGE sql IMMUTABLE STRICT PARALLEL SAFE AS
$$ SELECT rtrim(translate(encode(b, 'base64'), E'+/\n', '-_'), '=') $$;

-- SubjectPublicKeyInfo of an EC P-256 key, uncompressed point: a fixed 27-byte prefix ending in 0x04, then
-- x and y (32 bytes each). The JWK members in RFC 7638 order: crv, kty, x, y.
CREATE FUNCTION app.spki_jkt(spki bytea) RETURNS text
  LANGUAGE sql IMMUTABLE STRICT PARALLEL SAFE AS
$$ SELECT CASE WHEN length(spki) = 91
                AND substr(spki, 1, 27) = '\x3059301306072a8648ce3d020106082a8648ce3d03010703420004'::bytea
          THEN app.b64url(sha256(convert_to(
                 '{"crv":"P-256","kty":"EC","x":"' || app.b64url(substr(spki, 28, 32))
                 || '","y":"' || app.b64url(substr(spki, 60, 32)) || '"}', 'UTF8')))
          END $$;

ALTER TABLE app.device ADD COLUMN jkt text GENERATED ALWAYS AS (app.spki_jkt(public_key)) STORED;
CREATE INDEX device_user_jkt ON app.device (org_id, user_id, jkt);
"""


def upgrade() -> None:
    op.execute("SET LOCAL ROLE fv_owner")
    op.execute(SQL)


def downgrade() -> None:
    raise NotImplementedError("forward-only")
