"""Chunks the signed manifest disowns.

`app.audio_chunk` stays append-only, with one exception: once a session has its signed manifest and is
still receiving, a chunk the manifest disowns can be deleted: one whose seq it doesn't list, a plaintext
chunk of a hardened session, an encrypted chunk (of a baseline session, or of a hardened one when the
test decrypt found it isn't under the Session key), or a plaintext chunk with another digest. So a
chunk someone squatted before the phone uploaded no longer blocks the session forever. The restrictive
policy keeps every other chunk undeletable, even for the api.

Revision ID: 0012
Revises: 0011
"""

from alembic import op

revision = "0012"
down_revision = "0011"
branch_labels = None
depends_on = None

SQL = r"""
GRANT DELETE ON app.audio_chunk TO fv_app;
CREATE POLICY only_disowned_chunks ON app.audio_chunk AS RESTRICTIVE FOR DELETE TO fv_app
  USING (EXISTS (
    SELECT 1 FROM app.session s
    WHERE s.org_id = audio_chunk.org_id AND s.id = audio_chunk.session_id
      AND s.state = 'receiving' AND s.manifest IS NOT NULL
      AND (audio_chunk.encrypted OR s.manifest ? 'enc' OR NOT EXISTS (
            SELECT 1 FROM jsonb_array_elements(s.manifest -> 'audio' -> 'chunks') c
            WHERE (c ->> 'seq')::int = audio_chunk.seq AND c ->> 'sha256' = encode(audio_chunk.sha256, 'hex')))));
"""


def upgrade() -> None:
    op.execute("SET LOCAL ROLE fv_owner")
    op.execute(SQL)


def downgrade() -> None:
    raise NotImplementedError("forward-only")
