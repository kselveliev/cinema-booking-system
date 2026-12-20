#!/usr/bin/env bash
# Provider returns 503 -> retries exhaust -> breaker OPEN -> new bookings fail fast (503 + Retry-After)
# -> provider recovers -> HALF_OPEN -> CLOSED.
source "$(dirname "$0")/lib.sh"
trap reset_failure_mode EXIT
cb() { curl -sS "$RESERVATION/actuator/circuitbreakers" | jq -r '.circuitBreakers.paymentProvider.state'; }
step "Breaker state: $(cb)"
set_failure_mode '{"mode":"HTTP_503","operations":["AUTHORIZE"]}'
SCREENING=$(first_screening)
for i in $(seq 1 8); do
  SEAT=$(free_seats "$SCREENING" 1)
  CODE=$(curl -s -o /dev/null -w '%{http_code}' -X POST "$GATEWAY/api/v1/reservations" -H "Authorization: Bearer $(dev_token user-$((200 + i)))" \
    -H 'Content-Type: application/json' -H "Idempotency-Key: cb-$i-$(openssl rand -hex 6)" -d "{\"screeningId\":\"$SCREENING\",\"seatIds\":$SEAT}")
  echo "booking $i -> HTTP $CODE, breaker $(cb)"; sleep 1
done
step "Provider recovers"
reset_failure_mode
echo "waiting for open-state duration..."; sleep 16
echo "breaker: $(cb)"
SEAT=$(free_seats "$SCREENING" 1)
TOKEN=$(dev_token user-210)
ID=$(reserve "$TOKEN" "$SCREENING" "$SEAT" | jq -r .id)
wait_status "$TOKEN" "$ID" COMPLETED FAILED
echo "breaker: $(cb)"
