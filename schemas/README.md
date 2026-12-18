# Schemas: the contract between phone and server

JSON Schema 2020-12. These files are the source of truth. The Kotlin (`apps/android/core-model`, `fieldvoice.core.model.session` / `.review`) and Python (`packages/fieldvoice-core`) models are **hand-written and held to the schemas by conformance tests**, not generated: the event schema is a flat envelope with `if/then` bodies and an open set of types, which code generators don't model.

Both test suites check the same three things on the same files: every example round-trips losslessly; everything the models write validates against the schema; and the model knows exactly the event types the schema defines. Because both sides reproduce the corpus exactly, Kotlin → Python → Kotlin is lossless for it. **When you change a schema, add or update an example, and both suites will tell you which model to fix.**

| File | What it describes |
|---|---|
| `session-event.schema.json` | One line of a Session's `events.jsonl` (envelope + typed body). Unknown `type`s and properties must be ignored by readers |
| `trail-point.schema.json` | One line of `trail.jsonl` |
| `session-manifest.schema.json` | `manifest.json`, written last when a Session is sealed; sent with `POST /sessions/{sid}/finalize` |
| `draft-transcript.schema.json` | `draft.json`: the phone's on-device draft transcript (T5.16, T5.17), words with times from the first audio sample. Listed in the manifest's `files.draft` when it joins the package before the upload starts; `PUT /sessions/{sid}/draft` sends it. The server keeps it and never extracts from it |
| `phone-metrics.schema.json` | `POST /telemetry/metrics`: a batch of the phone's OpenTelemetry metrics (T5.18) in the OTLP/HTTP JSON encoding, cut down to a closed list of delta histograms (end of speech → result, upload queue lag, battery used and length per shift) whose attributes are booleans. The API refuses anything else before it passes a batch to the collector |
| `support-ticket.schema.json` | `POST /support/tickets`: "Report a problem" (T6.21). The worker's description, app and Android versions, the phone's newest redacted log lines and upload-queue counts. Closed: no field for audio, a transcript, a location or an ID |
| `session-open.schema.json` | `PUT /sessions/{sid}` at the Session's start: the start-time subset of the manifest, so chunks upload while it records (T2.4). Each property is defined exactly as in the manifest (a test checks it) |
| `review-bundle.schema.json` | `GET /sessions/{sid}/result`: what the phone reviews |
| `openapi.yaml` | OpenAPI 3.1, the v1 minimum slice (plan 13 T0.7). `$ref`s the files above. Each operation's `security` says whether the upload-only token is accepted (`oidc: [upload]`, 12 R5). The phone's client is hand-written in `apps/android/sync` (`fieldvoice.sync.api`) and a JVM test checks it covers every `operationId` |

`examples/` holds a complete example Session package (plus its `open.json`, and a `draft.json` the manifest lists) and `phone-metrics.json`, one batch with every phone metric; `fixtures/review-bundle/` holds canned results that the stub report endpoint (T4.1) and the phone's JVM tests both use: one per location verdict (`hazard-pin`, `cloud`, `corridor`, `candidates`, `unresolved`), an urgent unconfirmed hazard (`hazard-urgent`), one per review policy (`implicit`, `ask-slot`, `screen-only`), and Q&A answers (`answer`, `answer-refused`). A test checks that every verdict and policy stays covered and that geometry is closed `[lon, lat]` in the US. `tests/` validates everything, including the OpenAPI lint, `$ref` resolution and the 12 R10 contract test (no operation, push message or callback can start capture): `uv run --no-project --with pytest --with jsonschema --with pyyaml --with openapi-spec-validator pytest schemas`.

## Changes from the research drafts

- Taken from 08 §5.5–5.6 with Kannada examples replaced by en-US (ADR-0001).
- **`chunk` event:** its body field is `chunk_seq`, not `seq`. In 08 it collided with the envelope's `seq` (duplicate JSON key).
- **Review bundle:** 08 (`ReportDraft`, camelCase, per-locale summaries) and 09 (`ReviewBundle`) disagreed. The wire format is 09's `ReviewBundle` in snake_case, extended with what the phone's review needs from 08: `slots`, `review_policy`, `confidence`, and a `location.verdict` of pin / cloud / candidates / corridor / unresolved. `spoken_summary` is a single en-US string. Severity uses 09's scale (`info`…`critical`).
