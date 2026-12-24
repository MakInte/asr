"""Revoking a device and wiping it remotely (Rscribe T8.19, 10 §6.6).

Until now a device was revoked by setting `revoked_at` by hand. An admin now revokes one through the API,
with a reason, and may order a wipe with it or later:

* `revoked_by`, `revoke_reason`: who revoked the device and why (the reason stays on the server; the wipe
  command carries none of it).
* `wipe_jws`: the wipe command, signed once by the org's receipt key (the key the phone pinned at
  enrolment) and then handed out unchanged on every refused call from that device.
* `wipe_requested_at`, `wipe_requested_by`: when and by whom the wipe was ordered.
* `wipe_unsent`: the sessions the server had opened for the device and not received in full when the wipe
  was ordered. The admin confirmed losing them.
* `wipe_confirmed_at`: when the phone said it had erased its data, in an acknowledgement signed by its
  device key before it deleted that key.

A wipe needs a revocation: a device that may still call the API is never sent a wipe.

Revision ID: 0051
Revises: 0050
"""

from alembic import op

revision = "0051"
down_revision = "0050"
branch_labels = None
depends_on = None

SQL = r"""
ALTER TABLE app.device
  ADD COLUMN revoked_by        uuid,
  ADD COLUMN revoke_reason     text CHECK (length(revoke_reason) <= 500),
  ADD COLUMN wipe_jws          text,
  ADD COLUMN wipe_requested_at timestamptz,
  ADD COLUMN wipe_requested_by uuid,
  ADD COLUMN wipe_unsent       text[] NOT NULL DEFAULT '{}',
  ADD COLUMN wipe_confirmed_at timestamptz,
  ADD CONSTRAINT device_wipe_needs_revocation CHECK (wipe_requested_at IS NULL OR revoked_at IS NOT NULL),
  ADD CONSTRAINT device_wipe_signed CHECK ((wipe_requested_at IS NULL) = (wipe_jws IS NULL)),
  ADD CONSTRAINT device_wipe_confirmed_after CHECK (wipe_confirmed_at IS NULL OR wipe_requested_at IS NOT NULL);
"""

def upgrade() -> None:
    op.execute("SET LOCAL ROLE fv_owner")
    op.execute(SQL)


def downgrade() -> None:
    raise NotImplementedError("forward-only")
