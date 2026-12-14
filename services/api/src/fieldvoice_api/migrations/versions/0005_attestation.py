"""Key attestation at enrolment (plan 13 T5.3, 10 §6.1 and §6.5).

`app.device.attestation_status` is the enrolment verdict: `verified` (a Google root, hardware-backed),
`dev` (passed only with FV_ATTESTATION_ALLOW_SOFTWARE), `override` (failed, let in by an admin override),
`failed` (failed while the deployment doesn't require attestation). NULL for devices enrolled before T5.3.
The details stay in `attestation` jsonb next to the chain.

`app.attestation_override` is the logged admin override of 10 §6.5: one install of one org may enrol once
without a valid attestation. `fieldvoice-admin allow-unattested` writes it; enrolment marks it used.

Revision ID: 0005
Revises: 0004
"""

from alembic import op

revision = "0005"
down_revision = "0004"
branch_labels = None
depends_on = None

SQL = r"""
ALTER TABLE app.device ADD COLUMN attestation_status text
  CHECK (attestation_status IN ('verified', 'dev', 'override', 'failed'));

CREATE TABLE app.attestation_override (
  org_id     uuid NOT NULL REFERENCES app.org,
  install_id text NOT NULL,
  reason     text NOT NULL CHECK (length(reason) BETWEEN 1 AND 500),
  granted_by text NOT NULL,
  granted_at timestamptz NOT NULL DEFAULT now(),
  used_at    timestamptz,
  device_id  uuid,
  PRIMARY KEY (org_id, install_id)
);

ALTER TABLE app.attestation_override ENABLE ROW LEVEL SECURITY;
ALTER TABLE app.attestation_override FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON app.attestation_override AS PERMISSIVE FOR ALL TO fv_app
  USING (org_id = (SELECT app.current_org()))
  WITH CHECK (org_id = (SELECT app.current_org()));
-- fieldvoice-admin grants overrides as fv_owner (via fv_migrate), across orgs; RLS is forced on owners too.
CREATE POLICY admin_cli ON app.attestation_override AS PERMISSIVE FOR ALL TO fv_owner USING (true) WITH CHECK (true);
GRANT SELECT ON app.attestation_override TO fv_app;
GRANT UPDATE (used_at, device_id) ON app.attestation_override TO fv_app;
"""


def upgrade() -> None:
    op.execute("SET LOCAL ROLE fv_owner")
    op.execute(SQL)


def downgrade() -> None:
    raise NotImplementedError("forward-only")
