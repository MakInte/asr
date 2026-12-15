"""Hardened mode, upload and server (plan 13 T5.8, 10 §4.3, §4.10, 12 R3).

`app.audio_chunk.encrypted`: the chunk was uploaded as the phone stores it (FVE1 ciphertext under the
Session's key); its `sha256` is then over the ciphertext, the transport digest. The plaintext digests stay
in the signed manifest and are checked by the test decrypt, which sets `app.session.test_decrypted_at`
before the session completes and a receipt can be issued.

Revision ID: 0008
Revises: 0007
"""

from alembic import op

revision = "0008"
down_revision = "0007"
branch_labels = None
depends_on = None

SQL = r"""
ALTER TABLE app.audio_chunk ADD COLUMN encrypted boolean NOT NULL DEFAULT false;
ALTER TABLE app.session ADD COLUMN test_decrypted_at timestamptz;
"""


def upgrade() -> None:
    op.execute("SET LOCAL ROLE fv_owner")
    op.execute(SQL)


def downgrade() -> None:
    raise NotImplementedError("forward-only")
