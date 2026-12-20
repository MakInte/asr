# Appliance monitoring (plan 6.4)

Prometheus, Loki and Grafana run on the appliance itself. Alerts go out by mail through the utility's own SMTP relay. No vendor telemetry: every component's usage reporting, update checks and plugin downloads are off, and `services/api/tests/test_monitoring.py` checks that they stay off.

| Service | What it does |
|---|---|
| `ops-exporter` | `fieldvoice-admin ops-exporter`: queue depth and oldest waiting job per class, STT/LLM latency (p50/p95, last hour) and real-time factor, WAL archiving, backup age, certificate expiry, licence, free disk, api health (`fieldvoice_api/opsmetrics.py`) |
| `prometheus` | scrapes `ops-exporter`, the api's metrics through `otel`, and `dcgm` (GPU, only when `FV_GPU_METRICS` is true: `prometheus.sh` writes the target); evaluates `alerts.yml`; keeps 30 days (`FV_METRICS_RETENTION`) |
| `alertmanager` | mails alerts (`alertmanager.sh` writes its config from the settings below) |
| `loki` + `alloy` | the birdseye containers' logs, read from Docker's json-file logs on disk (no Docker socket), kept 30 days |
| `grafana` | the **Birdseye operations** dashboard and log search, at `/grafana/` on the site address |
| `dcgm` | NVIDIA GPU metrics (utilisation, temperature, memory), only with `--profile ai` |

## Settings (`/etc/birdseye/birdseye.env`)

| Variable | Default | |
|---|---|---|
| `FV_ALERT_MAIL_TO` | empty | who gets alerts, comma-separated. Empty: alerts show in Grafana only |
| `FV_SMTP_HOST`, `FV_SMTP_PORT`, `FV_SMTP_FROM` | –, 25, `birdseye@localhost` | the relay; the same settings the api uses for anchor mail |
| `FV_SMTP_REQUIRE_TLS` | `false` | `true` if the relay requires STARTTLS |
| `FV_OPS_ALLOW` | `private_ranges` | addresses allowed to open `/grafana/`, space-separated CIDRs. Narrow it to the operations subnet |
| `FV_GRAFANA_ADMIN_PASSWORD` | generated | Grafana user `admin`. `birdseye install` writes it; `birdseye upgrade` adds it to an older install |
| `FV_METRICS_RETENTION` | `30d` | how long Prometheus keeps metrics |
| `FV_GPU_METRICS` | `FV_PIPELINE` | `true` when the appliance runs with `--profile ai`. Prometheus scrapes `dcgm` only then; otherwise each scrape would send the name `dcgm` to the site's DNS server |

## Alerts

`alerts.yml` lists the alerts. Each has a severity: `critical` means look now; `warning` means look today. Every alert has a `promtool` unit test in `alerts.test.yml`.

- **Queues.** `SafetyQueueStuck` fires when a man-down or SOS job has waited 2 minutes. `QueueBacklog` fires when any other job has waited 30 minutes. `SpeechSlowerThanRealTime` fires when STT runs slower than real time for 15 minutes.
- **Backups.** `DatabaseBackupStale` fires when the newest full backup is over 26 h old. `WalArchiveFailing` fires when Postgres can't copy its write-ahead log to the backup disk. `ObjectBackupStale` fires when the object copy is over 2 h old.
- **Certificate, licence, disk and health.**
  - Certificate: `CertificateExpiring` warns 14 days before expiry; `CertificateExpiringSoon` is critical at 3 days.
  - Licence: `LicenceExpiring` and `LicenceNotValid`. The app keeps working either way; a banner shows.
  - Disk: `DiskLow` fires below 10% free and `DiskNearlyFull` below 5%.
  - Health: `ApiUnhealthy` and `GpuHot` (above 85 °C).
- **Monitoring itself.** `OpsExporterDown` fires when Prometheus can't scrape the exporter, so the alerts above couldn't fire. `OpsCheckFailing` fires when one of the exporter's checks keeps failing.

## Checks

```sh
cd deploy/appliance/monitoring
docker run --rm -v "$PWD":/w -w /w --entrypoint promtool prom/prometheus:v3.5.0 test rules alerts.test.yml
cd ../../../services/api && uv run pytest tests/test_monitoring.py -q
```

A smoke run on 2026-12-20 on the dev box used an internal-only Docker network. It ran Prometheus, Alertmanager, Loki, Alloy, Grafana, the exporter and a local SMTP sink. It was a single run, with synthetic log lines and backup files. Results:

- Prometheus scraped the exporter, and the 16 rules loaded.
- Grafana provisioned the dashboard, and its Prometheus and Loki datasources connected.
- Loki received the birdseye container's line and dropped another project's.
- With no api in that stack, `ApiUnhealthy` fired after 2 minutes, and the sink received `[FIRING:1] ApiUnhealthy`.
- Grafana tried to fetch its preinstalled plugins from grafana.com until `GF_PLUGINS_PREINSTALL_DISABLED` was set. After that its log showed no outbound attempts.

Plan 6.7's egress lab is the full check: it logs DNS, so it catches attempts that a log scan would miss.
