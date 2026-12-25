# The database image (Rscribe T7.25): PostGIS plus pgvector, for report and guide-chunk embeddings.
# postgis/postgis publishes amd64 only, so this runs emulated on Apple silicon, like the image it is built on.
# Build context: anything (nothing is copied). The release bundles it like fieldvoice/api, and its SBOM
# entry and manifest digest come from `birdseye build` (images named in deploy/appliance/docker-compose.yml).
# The base is pinned by digest; the apt version is pinned too, so a rebuild gets the same extension. If PGDG
# drops that version, move both pins together and re-run the API tests (they build this image).
FROM postgis/postgis:18-3.7@sha256:5444531ee802df86c55f9c9b36f95b1c56b99768278c48105e9e927fe8359a7a
ARG PGVECTOR_VERSION=1.0.0-1.pgdg13+1
RUN apt-get update \
    && apt-get install -y --no-install-recommends "postgresql-18-pgvector=${PGVECTOR_VERSION}" \
    && rm -rf /var/lib/apt/lists/*
