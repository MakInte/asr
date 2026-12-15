# api + migrate image (09 §7.1 server.Dockerfile, minimum slice). Build context: the repo root.
FROM python:3.12.13-slim-bookworm
COPY --from=ghcr.io/astral-sh/uv:0.12.16 /uv /bin/uv
ENV UV_COMPILE_BYTECODE=1 UV_LINK_MODE=copy UV_PROJECT_ENVIRONMENT=/opt/venv PATH=/opt/venv/bin:$PATH
WORKDIR /src/services/api
COPY packages/fieldvoice-core /src/packages/fieldvoice-core
COPY services/api/pyproject.toml services/api/uv.lock /src/services/api/
RUN uv sync --locked --no-dev --no-install-project
COPY services/api /src/services/api
COPY schemas/fixtures/review-bundle /src/schemas/fixtures/review-bundle
RUN uv sync --locked --no-dev --no-editable && useradd --system --uid 10001 fv \
    && install -d -o fv -m 700 /keys   # the unwrap service's key volume (T5.8) takes this owner
USER fv
EXPOSE 8000
CMD ["uvicorn", "fieldvoice_api.main:app", "--host", "0.0.0.0", "--port", "8000", "--workers", "2", "--proxy-headers", "--forwarded-allow-ips", "*"]
