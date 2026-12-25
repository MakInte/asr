"""Protocol retrieval (Rscribe plan T7.26): guide chunks, their index state, and a report's procedure refs.

* `app.guide_chunk`: a guide version's text cut into sections of about 400 tokens (protocols.py). `text` is
  exactly `char_start`…`char_end` of the version's extracted text, so a quote found in a chunk has a place
  in the document. Chunks of an old version stay: a report cited them. Their vectors are
  `app.text_embedding` rows of kind `guide_chunk`.
* `app.guide_version` gains its index state (`fv:index_guide`): when it was read, how many chunks it gave,
  and a note when it gave none (a scanned PDF, an image or a video).
* `app.report_protocol`: the procedure passages that apply to a report, each quote checked to be a literal
  substring of its chunk. One row per report, replaced when the report's text changes. Not part of the
  report's versioned body: it is the server's reading, not something a person reviews or edits.

RLS: tenant only, like the guide tables.

Revision ID: 0046
Revises: 0045
"""

from alembic import op

revision = "0046"
down_revision = "0045"
branch_labels = None
depends_on = None

SQL = r"""
CREATE TABLE app.guide_chunk (
  org_id        uuid NOT NULL,
  id            text NOT NULL DEFAULT app.new_id('gck') CHECK (id ~ '^gck_[0-9a-f]{32}$'),
  guide_id      text NOT NULL,
  version       int NOT NULL,
  seq           int NOT NULL CHECK (seq >= 0),
  section_path  text NOT NULL DEFAULT '' CHECK (char_length(section_path) <= 1000),
  text          text NOT NULL CHECK (char_length(text) BETWEEN 1 AND 20000),
  char_start    int NOT NULL CHECK (char_start >= 0),
  char_end      int NOT NULL,
  created_at    timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (org_id, id),
  UNIQUE (org_id, guide_id, version, seq),
  CHECK (char_end > char_start),
  FOREIGN KEY (org_id, guide_id, version) REFERENCES app.guide_version (org_id, guide_id, version)
);

ALTER TABLE app.guide_version
  ADD COLUMN indexed_at   timestamptz,
  ADD COLUMN index_chunks int CHECK (index_chunks >= 0),
  ADD COLUMN index_note   text CHECK (char_length(index_note) <= 500);

CREATE TABLE app.report_protocol (
  org_id        uuid NOT NULL,
  report_id     text NOT NULL,
  refs          jsonb NOT NULL DEFAULT '[]' CHECK (jsonb_typeof(refs) = 'array'),
  query_sha256  bytea NOT NULL CHECK (octet_length(query_sha256) = 32),
  model         text NOT NULL CHECK (char_length(model) BETWEEN 1 AND 200),
  dropped       int NOT NULL DEFAULT 0 CHECK (dropped >= 0),   -- quotes the check threw out
  updated_at    timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (org_id, report_id),
  FOREIGN KEY (org_id, report_id) REFERENCES app.report (org_id, id)
);

ALTER TABLE app.guide_chunk ENABLE ROW LEVEL SECURITY;
ALTER TABLE app.guide_chunk FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON app.guide_chunk AS PERMISSIVE FOR ALL TO fv_app
  USING (org_id = (SELECT app.current_org())) WITH CHECK (org_id = (SELECT app.current_org()));
CREATE POLICY admin_cli ON app.guide_chunk AS PERMISSIVE FOR ALL TO fv_owner USING (true) WITH CHECK (true);

ALTER TABLE app.report_protocol ENABLE ROW LEVEL SECURITY;
ALTER TABLE app.report_protocol FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON app.report_protocol AS PERMISSIVE FOR ALL TO fv_app
  USING (org_id = (SELECT app.current_org())) WITH CHECK (org_id = (SELECT app.current_org()));
CREATE POLICY admin_cli ON app.report_protocol AS PERMISSIVE FOR ALL TO fv_owner USING (true) WITH CHECK (true);

GRANT SELECT, INSERT, DELETE ON app.guide_chunk TO fv_app;
GRANT UPDATE (indexed_at, index_chunks, index_note) ON app.guide_version TO fv_app;
GRANT SELECT, INSERT, UPDATE ON app.report_protocol TO fv_app;
"""


def upgrade() -> None:
    op.execute("SET LOCAL ROLE fv_owner")
    op.execute(SQL)


def downgrade() -> None:
    raise NotImplementedError("forward-only")
