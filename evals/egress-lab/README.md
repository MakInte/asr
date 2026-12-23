# Egress lab (plan 6.7)

`uv run birdseye-egress-lab` (in `packages/birdseye`) runs the whole appliance, as the release bundle ships it, on a
Docker network with no route out. Every container's DNS goes to a logging resolver (`birdseye/dnslog.py`) that
answers NXDOMAIN and records each query. The run fails on any lookup except the site's own name.

Self-checks, so a quiet log can't hide a bypass:

- **canary**: the api looks up a random name, which must appear in the log (DNS really goes through the logger);
- **direct IP**: the api connects to 1.1.1.1:443, 8.8.8.8:53 and 140.82.112.3:443, and each must be blocked;
- **the appliance is working**: HTTPS through Caddy, Keycloak's realm, ops-exporter (no scrape errors, a fresh base
  backup), Prometheus targets up, Grafana healthy.

After the checks it soaks (default 600 s) so timers fire, then writes `evals/egress-lab/<date>-<id>.json`.

With `--ai-gguf F --ai-embed-gguf F --ai-stt DIR` the `ai` profile runs too (Rscribe T8.14): llama.cpp's CPU
build of the same tag for `ai` and `embed` with the small GGUFs given, Parakeet on the CPU in the stt-worker, no
dcgm. The lab asks `ai` for a completion and `embed` for an embedding from the api (on the `ai` network since
T7.26), and tries the direct addresses from inside the `ai` container with `embed:8080` as a control.
`--without a,b` leaves services out to fit a small host; checks that need them are recorded as skipped.

A lookup of the appliance's own service names (a container not up yet or restarting) is recorded in
`service_name_lookups` and does not fail the run. Containers Docker restarted, and OOM kills, are in `restarted`.

Limits, also recorded in each result: without `--ai-gguf` the `ai` profile is not run; with it, the CUDA image, the
production models and dcgm are not; connections to literal addresses are blocked, not logged; timers longer than
the soak don't fire; the environment is synthetic (generated secrets, self-signed certificate, no licence, no users).

## Runs

All data is synthetic.

| Run | Commit | Result | What it found |
|---|---|---|---|
| 2026-12-20 688be7 | `13ed415` | start-up failed | `migrate` got *connection refused*: on a fresh volume the db reported healthy while the image's init server listened only on its socket. Fixed in `194016b` (healthcheck over TCP). |
| [2026-12-20 a06663](2026-12-20-a06663.json) | `8824d8d` | **FAIL**, 12 lookups | Prometheus asked for `dcgm` 10 times (A + AAAA every scrape): the GPU exporter runs only with `--profile ai`, and Docker forwards names it doesn't know to the host's DNS. Fixed in `665865e` (the gpu target is listed only when `FV_GPU_METRICS` is true). The api asked for `idp` twice while Keycloak was being OOM-killed on the 2 GB lab VM. Canary logged, direct IPs blocked, no internet names. |
| [2026-12-23 35ea37](2026-12-23-35ea37.json) | `4047d952` | **FAIL**, 4 lookups | Docker VM now 4 GB. Keycloak's Liquibase looked up `config.liquibase.com` (its usage analytics, on by default). Fixed in `8059767d`. Prometheus asked for `ops-exporter` before it started (now recorded as a service name; ordering fixed in `e6360bd9`). |
| [2026-12-23 b957cb](2026-12-23-b957cb.json) | `72b5fc99` | **PASS** | Whole appliance without the `ai` profile: all 7 checks, 0 outside lookups, canary logged, 600 s soak. Two `ops-exporter` service-name lookups from Prometheus at start-up (fixed later in `e6360bd9`). |
| [2026-12-23 361d9f](2026-12-23-361d9f.json) | `e8741645` | FAIL (probe) | First `ai` run on the CPU, monitoring and backups left out. 0 outside lookups. The AI checks ran inside the stt-worker, which the 4 GB VM kept OOM-killing while it loaded Parakeet, so they could not run. Fixed in `72bd3322` (ask from the api, probe from `ai`). |
| [2026-12-23 2630ef](2026-12-23-2630ef.json) | `3c674cef` | **PASS** (`ai` on the CPU, partial) | All 9 checks, monitoring and backups left out, Keycloak heap 320 MB, 600 s soak, 0 outside lookups, canary logged. `ai` (Qwen3-Embedding-0.6B Q8 as a stand-in chat model) answered a completion and `embed` (nomic-embed-text v1.5) a 768-dim embedding; from inside `ai`, 1.1.1.1, 8.8.8.8 and 140.82.112.3 were unreachable while `embed:8080` connected. The stt-worker was OOM-killed 19 times while loading Parakeet: its start-ups are covered, its transcription work is not. |

On this Mac the Docker VM has 4 GB shared with other projects: the full appliance passes, but with the `ai`
profile the monitoring stack and backups are left out and the stt-worker is still OOM-killed while loading.

Note for the appliance: whenever a service is stopped (an upgrade, a crash), Docker forwards lookups of its name
to the host's resolver, so the site's DNS server sees bare service names such as `idp`. No user data goes with
them, but the site may see them in its DNS logs.
