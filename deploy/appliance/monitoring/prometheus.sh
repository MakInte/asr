#!/bin/sh
# Prometheus for the appliance (plan 6.4). The GPU exporter (dcgm) runs only with the ai profile; scraping it
# when it isn't there makes Docker pass the name "dcgm" to the site's own DNS server every 15 s (found by the
# egress lab, plan 6.7). So the gpu target is a file written here: dcgm:9400 when FV_GPU_METRICS is true,
# nothing otherwise. Set FV_GPU_METRICS=true with --profile ai (FV_PIPELINE is on everywhere now, GPU or not).
set -eu
mkdir -p /prometheus/targets
case "${FV_GPU_METRICS:-false}" in
  true) echo '[{"targets": ["dcgm:9400"]}]' ;;
  false) echo '[]' ;;
  *) echo "FV_GPU_METRICS must be true or false, not '${FV_GPU_METRICS}'" >&2; exit 1 ;;
esac > /prometheus/targets/gpu.json.new
mv /prometheus/targets/gpu.json.new /prometheus/targets/gpu.json
exec /bin/prometheus "$@"
