#!/usr/bin/env bash
# Runs a k6 scenario from load-tests/ inside Docker against the running compose stack.
# Usage: ./scripts/run-load-test.sh search-load|booking-contention|booking-throughput [extra k6 args]
# Results: load-tests/results/<scenario>-<timestamp>.json (git-ignored) and the k6 summary on stdout.
source "$(dirname "$0")/lib.sh"
SCENARIO="${1:?scenario name}"; shift
NETWORK=$(docker network ls --format '{{.Name}}' | grep -m1 'cinema-booking-system_default')
STAMP=$(date +%Y%m%d-%H%M%S)
docker run --rm -i --network "$NETWORK" \
  -v "$ROOT/load-tests:/scripts" \
  -e BASE_URL=http://api-gateway:8080 -e JWT_SECRET="$JWT_SECRET" \
  grafana/k6:1.3.0 run --summary-export "/scripts/results/$SCENARIO-$STAMP.json" "$@" "/scripts/$SCENARIO.js"
