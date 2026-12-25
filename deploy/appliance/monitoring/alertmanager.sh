#!/bin/sh
# Alertmanager for the appliance (plan 6.4): mails alerts to FV_ALERT_MAIL_TO (comma-separated) through the
# utility's own relay (FV_SMTP_HOST, FV_SMTP_PORT, FV_SMTP_FROM, the same settings the api uses). With no
# recipient or relay, alerts show in Grafana only. Clustering is off: one appliance, no peers to gossip with.
set -eu
host=${FV_SMTP_HOST:-} port=${FV_SMTP_PORT:-25} from=${FV_SMTP_FROM:-birdseye@localhost} to=${FV_ALERT_MAIL_TO:-}
tls=${FV_SMTP_REQUIRE_TLS:-false}
case "$host$port$from$to$tls" in
  *"'"*|*'"'*|*'\'*|*'{'*|*'}'*)
    echo "alertmanager: quotes, backslashes and braces aren't allowed in the SMTP settings" >&2; exit 1 ;;
esac
case "$tls" in true|false) ;; *) echo "alertmanager: FV_SMTP_REQUIRE_TLS is true or false" >&2; exit 1 ;; esac
conf=/alertmanager/alertmanager.yml
{
  echo "route:"
  echo "  receiver: site"
  echo "  group_by: [alertname]"
  echo "  group_wait: 30s"
  echo "  group_interval: 5m"
  echo "  repeat_interval: 4h"
  echo "  routes:"
  echo "    - { matchers: ['severity=\"critical\"'], receiver: site, repeat_interval: 1h }"
  echo "receivers:"
  echo "  - name: site"
  if [ -n "$host" ] && [ -n "$to" ]; then
    echo "    email_configs:"
    echo "      - to: '$to'"
    echo "        from: '$from'"
    echo "        smarthost: '$host:$port'"
    echo "        require_tls: $tls"
    echo "        send_resolved: true"
  else
    echo "alertmanager: FV_SMTP_HOST or FV_ALERT_MAIL_TO is empty; alerts show in Grafana only" >&2
  fi
} > "$conf"
exec /bin/alertmanager --config.file="$conf" --storage.path=/alertmanager --cluster.listen-address= \
  --web.external-url="https://${FV_SITE_ADDRESS:-localhost}/grafana/alerting/list" --web.route-prefix=/ "$@"
