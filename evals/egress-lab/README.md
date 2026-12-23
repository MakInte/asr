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

Limits, also recorded in each result: the `ai` profile (GPU, llama.cpp, dcgm) is not run; connections to literal
addresses are blocked, not logged; timers longer than the soak don't fire; the environment is synthetic (generated
secrets, self-signed certificate, no licence, no users).

## Runs

All data is synthetic.

| Run | Commit | Result | What it found |
|---|---|---|---|
| 2026-12-20 688be7 | `13ed415` | start-up failed | `migrate` got *connection refused*: on a fresh volume the db reported healthy while the image's init server listened only on its socket. Fixed in `194016b` (healthcheck over TCP). |
| [2026-12-20 a06663](2026-12-20-a06663.json) | `8824d8d` | **FAIL**, 12 lookups | Prometheus asked for `dcgm` 10 times (A + AAAA every scrape): the GPU exporter runs only with `--profile ai`, and Docker forwards names it doesn't know to the host's DNS. Fixed in `665865e` (the gpu target is listed only when `FV_GPU_METRICS` is true). The api asked for `idp` twice while Keycloak was being OOM-killed on the 2 GB lab VM. Canary logged, direct IPs blocked, no internet names. |

No passing run yet: on this Mac the Docker VM has 2 GB, and with the other stacks running Keycloak can't start
(killed even at a 384 MB heap). The next run needs a Docker VM with about 4 GB.

Note for the appliance: whenever a service is stopped (an upgrade, a crash), Docker forwards lookups of its name
to the host's resolver, so the site's DNS server sees bare service names such as `idp`. No user data goes with
them, but the site may see them in its DNS logs.
