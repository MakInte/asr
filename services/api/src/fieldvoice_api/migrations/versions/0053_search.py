"""Search over reports, fault notes and transcripts (search.py).

Stored `search` columns, because `@@` isn't LEAKPROOF: under row security no GIN index is used for it, so a
search reads the org's rows, and making each row's tsvector again would be most of the work.
`app.search_vector` splits what the text parser keeps together: "P-1043" and "P1043" are both `p 1043`, so an
id is found however it was written, and "wire_down" is two words. It is cut at 200,000 characters: a tsvector
has a size limit, and a long transcript must never fail its insert.

`asset.ref_norm` and `name_norm` are the asset's id and name as ids compare (numbers.normalize_id): plain
columns, whose `=` can use an index under row security.

A transcript gets a vector of its own (`owner_kind` 'transcript', the session's id): on the eval set
(evals/search) it finds far more than the summary's.

Revision ID: 0053
Revises: 0052
"""

from alembic import op

revision = "0053"
down_revision = "0052"
branch_labels = None
depends_on = None

SQL = r"""
CREATE FUNCTION app.search_text(t text) RETURNS text LANGUAGE sql IMMUTABLE PARALLEL SAFE AS $$
  SELECT regexp_replace(regexp_replace(left(coalesce(t, ''), 200000), '([[:alnum:]])[-_](?=[[:alnum:]])', '\1 ', 'g'),
                        '([[:alpha:]])(?=[0-9])', '\1 ', 'g')
$$;
CREATE FUNCTION app.search_vector(t text) RETURNS tsvector LANGUAGE sql IMMUTABLE PARALLEL SAFE AS $$
  SELECT to_tsvector('pg_catalog.english'::regconfig, app.search_text(t))
$$;

ALTER TABLE app.report ADD COLUMN search tsvector GENERATED ALWAYS AS (app.search_vector(
  coalesce(body->>'title', '') || ' . ' || coalesce(body#>>'{fields,summary}', '') || ' . ' ||
  coalesce(body#>>'{fields,hazard}', '') || ' . ' || coalesce(body#>>'{fields,asset_type}', '') || ' . ' ||
  coalesce(body#>>'{fields,asset_id}', '') || ' . ' || coalesce(body#>>'{fields,circuit}', ''))) STORED;
ALTER TABLE app.session_transcript ADD COLUMN search tsvector GENERATED ALWAYS AS (app.search_vector(text)) STORED;
ALTER TABLE app.session_verification
  ADD COLUMN search tsvector GENERATED ALWAYS AS (app.search_vector(verified_text)) STORED;
ALTER TABLE app.hazard_flag
  ADD COLUMN search tsvector GENERATED ALWAYS AS (app.search_vector(hazard_type || ' . ' || coalesce(note, ''))) STORED;
ALTER TABLE app.hazard_flag_revision ADD COLUMN search tsvector GENERATED ALWAYS AS (app.search_vector(note)) STORED;

ALTER TABLE app.asset
  ADD COLUMN ref_norm text GENERATED ALWAYS AS (upper(regexp_replace(external_id, '[^A-Za-z0-9]', '', 'g'))) STORED,
  ADD COLUMN name_norm text GENERATED ALWAYS AS (upper(regexp_replace(name, '[^A-Za-z0-9]', '', 'g'))) STORED;
CREATE INDEX asset_ref_norm ON app.asset (org_id, ref_norm);
CREATE INDEX asset_name_norm ON app.asset (org_id, name_norm);

ALTER TABLE app.text_embedding DROP CONSTRAINT text_embedding_owner_kind_check;
ALTER TABLE app.text_embedding ADD CONSTRAINT text_embedding_owner_kind_check
  CHECK (owner_kind IN ('report', 'guide_chunk', 'transcript'));
"""


def upgrade() -> None:
    op.execute("SET LOCAL ROLE fv_owner")
    op.execute(SQL)


def downgrade() -> None:
    raise NotImplementedError("forward-only")
