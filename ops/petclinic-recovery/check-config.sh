#!/bin/sh
# Validate generated configs using the same binaries as the demo, without starting the demo.
set -eu
root=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
check_dir=$(mktemp -d)
trap 'rm -rf -- "$check_dir"' EXIT
SRE_ALERT_WEBHOOK_TOKEN=validation-only-not-a-real-token-00000000 \
  python3 "$root/configure.py" --service-id 00000000-0000-0000-0000-000000000001 \
  --webhook-url http://10.0.2.2:8080/api/webhooks/alertmanager --output "$check_dir"
docker run --rm --entrypoint /bin/promtool \
  -v "$check_dir/prometheus.yml:/etc/prometheus/prometheus.yml:ro" \
  -v "$check_dir/rules.yml:/etc/prometheus/recovery-rules.yml:ro" \
  prom/prometheus:v3.5.4 check config /etc/prometheus/prometheus.yml
chmod 755 "$check_dir"
docker run --rm --entrypoint /bin/amtool \
  -v "$check_dir:/etc/alertmanager:ro" \
  prom/alertmanager:v0.28.1 check-config /etc/alertmanager/alertmanager.yml
