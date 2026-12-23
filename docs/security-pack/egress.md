# Egress: what leaves the appliance

Utilities in the pilot accept only local hosting: no outside servers or services. This page records how
Rscribe shows that the appliance makes no outbound connections, what the two optional public-data pulls send
when an admin turns them on, and what has not been tested.

There are two kinds of evidence:

1. a **static check** of the code and configuration, on every commit;
2. the **egress lab**, which runs the release on a network with no way out and logs every DNS lookup.

## 1. The static check

`python3 tools/check-egress.py` (run in CI on every push) fails when:

- the appliance's configuration or server code names a host outside the appliance. This means an `http(s)` URL
  whose host is not loopback, a Compose service, or a reserved test name (`.invalid`, `.example`, `.test`,
  `.local`);
- Compose runs an image that exists to reach the internet (cloudflared, tailscale, ngrok, frpc);
- the Android app depends on Google services: `com.google.firebase`, `com.google.android.gms`,
  `play-services`, Firebase plugins.

Each known exception is one line in `tools/egress-baseline.txt` (path, finding, reason). A new finding not in
the baseline fails the check. So does a baseline line that no longer matches anything, so the list can only
shrink. On 2026-12-23 the check passes with 19 known exceptions:

| Kind | Lines | What they are |
|---|---|---|
| Identifiers, never fetched | 8 | XML namespace names written into KML and GPX exports; OGC conformance and CRS URIs; licence and model-card links in `MODEL-NOTICES.md`; a docstring recording where the bundled attestation roots came from |
| Opt-in public-data pulls | 4 | The weather pull (NWS, IEM) and the admin-run public-data fetch (Census TIGER/Line, EIA-861). See section 3 |
| Development only | 1 | The `tunnel` profile in the development compose file (`deploy/docker-compose.yml`, for `deploy/tunnel.sh`). It is not started on an appliance |
| Phone work still to do | 4 | Fused location from Google Play services (two source files, two catalogue lines). To be replaced by the platform `LocationManager` |
| Not a use | 2 | The build check that fails on any Firebase component in the merged manifest; the passkey screen asking whether Play services is installed (a package-name lookup, no connection) |

## 2. The egress lab

`cd packages/birdseye && uv run birdseye-egress-lab` (`src/birdseye/egresslab.py`) does the following:

1. It resolves the appliance's compose file the way the release bundle ships it.
2. It puts every service on Docker networks marked `internal`, which have no route out.
3. It points every container's DNS at a logging resolver (`birdseye/dnslog.py`). The resolver answers
   NXDOMAIN to every name and records the query.
4. It brings the appliance up and checks that it works:
   - HTTPS through Caddy;
   - Keycloak's realm;
   - the ops exporter (no scrape errors, a fresh base backup and object mirror);
   - Prometheus targets up;
   - Grafana healthy.
5. It checks that the lab itself is not hiding anything:
   - **canary**: the api looks up a random name, and the name must appear in the log, which proves DNS really
     goes through the logger;
   - **direct IP**: the api connects to `1.1.1.1:443`, `8.8.8.8:53` and `140.82.112.3:443`, and each must be
     blocked.
6. It soaks (600 s by default) so timers fire, then reads the log.

Every lookup except the canary and the site's own name fails the run. A lookup of one of the appliance's own
service names (for example `ops-exporter` while that container is starting) is recorded separately and does
not fail the run; see "Service names" below.

With `--ai-gguf`, `--ai-embed-gguf` and `--ai-stt`, the `ai` profile runs too:

- `ai` and `embed` run llama.cpp's **CPU** build of the same release tag (`server-b10964` instead of
  `server-cuda-b10964`), with the small GGUF files given;
- the stt-worker runs Parakeet on the CPU;
- the GPU exporter (dcgm) is left out.

The lab then asks `ai` for a completion and `embed` for an embedding from the api, the appliance's own client
of both. It tries the direct addresses again from inside the `ai` container, with `embed:8080` as a control
that must connect.

`--without` leaves services out to fit a small lab host. Checks that need a left-out service are recorded as
skipped, and the result's limits name the services.

### Runs

All data is synthetic. Each result is in `evals/egress-lab/`.

| Run | What ran | Result |
|---|---|---|
| 2026-12-20 a06663 | the whole appliance, Docker VM 2 GB | **FAIL**: Prometheus looked up `dcgm` on every scrape (fixed in `665865e`); Keycloak OOM-killed |
| 2026-12-23 35ea37 | the whole appliance, 4 GB | **FAIL**: Keycloak's Liquibase looked up `config.liquibase.com` (fixed in `8059767d`) |
| 2026-12-23 b957cb | the whole appliance without the `ai` profile | **PASS**: all 7 checks, 0 outside lookups, canary logged, 600 s soak |
| 2026-12-23 361d9f | `ai` profile on the CPU, monitoring and backups left out | FAIL (probe): 0 outside lookups, but the AI checks ran inside the stt-worker, which kept being OOM-killed. Fixed in `72bd3322` |
| 2026-12-23 2630ef | the same, probes from the api and from `ai` | **PASS**: all 9 checks, 0 outside lookups. `ai` answered a completion and `embed` a 768-dimension embedding; from inside `ai` the three public addresses were unreachable while `embed:8080` connected. The stt-worker was OOM-killed 19 times while loading Parakeet |

`evals/egress-lab/README.md` has the details of each run.

### What the runs found

- **Keycloak's Liquibase phoned home.** Keycloak runs Liquibase for its schema, and recent Liquibase versions
  send usage analytics by default, starting with a lookup of `config.liquibase.com`. Run 35ea37 caught the lookup. Fixed in `8059767d`:
  `-Dliquibase.analytics.enabled=false` and `LIQUIBASE_ANALYTICS_ENABLED=false` in both compose files. The next
  run (b957cb) made no outside lookups.
- **Prometheus asked for the GPU exporter** (`dcgm`) on every scrape when the `ai` profile was off. Fixed in
  `665865e`: the GPU target is listed only when `FV_GPU_METRICS` is true.
- **Prometheus asked for `ops-exporter` once at start-up**, before that container existed. It is the
  appliance's own name, but Docker forwarded it to the host's resolver. Fixed in `e6360bd9`: Prometheus now
  waits for the services it scrapes.

### Service names

When a container does not exist yet, or is restarting, or has stopped, Docker's embedded DNS does not know its
name and forwards the lookup to the host's resolver. At a site, that means the site's DNS server may log
bare names such as `idp` or `ops-exporter` during an upgrade or a crash. No user data goes with them. The lab
records these lookups (`service_name_lookups`) instead of failing on them. A site that wants to avoid even
this can give the appliance host a resolver that answers locally.

## 3. Outbound features an admin can turn on

None of these runs unless an admin turns it on. None sends customer, utility or contact details. The
features they feed keep working from imported files when they are off or when the source is down.

| Feature | Turned on by | Sends | User-Agent |
|---|---|---|---|
| Weather pull (T7.32): NWS alerts, zone outlines, station observations from `api.weather.gov`; IEM Local Storm Reports from `mesonet.agron.iastate.edu` | the org setting `weather_pull` and `PUT /weather-pull` with areas and stations | Only the configured two-letter state or marine area codes and station ids, which are public places. Connects over IPv4 first | `Rscribe appliance` |
| Public-data fetch (T7.33): Census TIGER/Line counties and 2020 blocks (`www2.census.gov`); the EIA-861 annual zip (`www.eia.gov`) | an admin running `public-data-fetch` by hand | The states asked for (Census). The EIA request names nothing, because the file is national | `rscribe` (Census); Python's default (EIA, because its CDN refuses custom ones) |
| Imagery fetch (T7.31): USGS National Map `USGSImageryOnly` tiles (`basemap.nationalmap.gov`) | an admin running `birdseye imagery fetch --bbox` by hand | The bounding box, which reveals the service territory's extent | `rscribe` |
| Attestation revocation list (T8.12) | not fetched by the appliance: an admin downloads `android.googleapis.com/attestation/status` on another machine and runs `birdseye attestation import` | nothing from the appliance | n/a |

The lab runs with these off, the default, so it does not exercise them.

## Limits

- **The production AI path has not been run in the lab.** The lab host is a Mac with no NVIDIA GPU, so the
  CUDA image, the production models (Qwen3-VL-30B-A3B, Parakeet on the GPU) and dcgm have not run under the
  lab. The CPU run uses the same llama.cpp release and the same compose wiring, with small models.
- **Memory.** The Docker VM on the lab Mac has 4 GB, shared with other projects. The AI run left out the
  monitoring stack and the backup services, and capped Keycloak's heap. The stt-worker was OOM-killed while
  loading Parakeet. Its lookups during each start-up are in the log, but its work after start-up is not.
- Timers longer than the soak (daily anchors, for example) did not fire.
- Connections to literal IP addresses are blocked by the internal network, not logged. The direct-IP checks
  show they are blocked; they do not show that nothing tried.
- The environment is synthetic: generated secrets, a self-signed certificate, no licence, no users, no field
  traffic from phones.
- The Android app is not covered by the lab. The static check covers its dependencies. The phone talks only
  to the appliance, but it still uses fused location from Play services (see the baseline), and passkeys go
  through the platform Credential Manager (T8.8).
