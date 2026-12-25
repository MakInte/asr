"""Text embeddings (Rscribe plan T7.25): `app.text_embedding`, on pgvector.

One row per owner and model: a report (its title and summary, for fault linking and retrieval) or a guide
chunk (protocol retrieval, T7.26). `vec` is L2-normalised, so cosine distance (`<=>`) is the measure and the
HNSW index uses `vector_cosine_ops`. Every model is stored at 1024 dimensions: Qwen3-Embedding-0.6B's own
size, and a larger Qwen3 model is cut to its first 1024 (Matryoshka) and renormalised, so a model change is a
re-embed (`fieldvoice-admin reembed`), not a migration. `model` says which model made the row; a query only
compares rows of one model. `content_sha256` is the text the vector came from, so an unchanged text isn't
embedded again.

`owner_id` has no foreign key: it names a row of `app.report` or (T7.26) `app.guide_chunk`, by
`owner_kind`.

The `vector` extension is created by the superuser (`sql/bootstrap.sql`, or `birdseye upgrade` on an
existing appliance): fv_migrate can't.

RLS: tenant only. pgvector 0.8+ iterative index scans (`SET LOCAL hnsw.iterative_scan`) keep a filtered
nearest-neighbour query from coming back short when the org's rows are a small part of the index.

Revision ID: 0045
Revises: 0044
"""

from alembic import op

revision = "0045"
down_revision = "0044"
branch_labels = None
depends_on = None

SQL = r"""
CREATE TABLE app.text_embedding (
  org_id          uuid NOT NULL,
  owner_kind      text NOT NULL CHECK (owner_kind IN ('report', 'guide_chunk')),
  owner_id        text NOT NULL CHECK (char_length(owner_id) <= 64),
  model           text NOT NULL CHECK (char_length(model) BETWEEN 1 AND 120),
  dim             smallint NOT NULL CHECK (dim = 1024),
  vec             vector(1024) NOT NULL,
  content_sha256  bytea NOT NULL CHECK (octet_length(content_sha256) = 32),
  created_at      timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (org_id, owner_kind, owner_id, model)
);
CREATE INDEX text_embedding_hnsw ON app.text_embedding USING hnsw (vec vector_cosine_ops);

ALTER TABLE app.text_embedding ENABLE ROW LEVEL SECURITY;
ALTER TABLE app.text_embedding FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON app.text_embedding AS PERMISSIVE FOR ALL TO fv_app
  USING (org_id = (SELECT app.current_org())) WITH CHECK (org_id = (SELECT app.current_org()));
CREATE POLICY admin_cli ON app.text_embedding AS PERMISSIVE FOR ALL TO fv_owner USING (true) WITH CHECK (true);
GRANT SELECT, INSERT, UPDATE, DELETE ON app.text_embedding TO fv_app;
"""


def upgrade() -> None:
    op.execute(r"""DO $$ BEGIN
      IF NOT EXISTS (SELECT 1 FROM pg_extension WHERE extname = 'vector') THEN
        RAISE EXCEPTION 'the vector extension (pgvector) is missing: as the superuser run '
          '"CREATE EXTENSION IF NOT EXISTS vector;" on a db image that has it (deploy/db.Dockerfile; '
          'sql/bootstrap.sql does this on a new install, birdseye upgrade on an appliance)';
      END IF;
    END $$""")
    op.execute("SET LOCAL ROLE fv_owner")
    op.execute(SQL)


def downgrade() -> None:
    raise NotImplementedError("forward-only")
