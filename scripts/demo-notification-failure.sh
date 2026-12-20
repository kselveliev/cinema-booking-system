#!/usr/bin/env bash
# Email provider fails -> retries with backoff -> FAILED (dead letter) -> booking unaffected -> replay -> SENT
source "$(dirname "$0")/lib.sh"
internal() { curl -sS -X "$1" "$NOTIFICATION$2" -H "X-Internal-Token: $INTERNAL_API_TOKEN"; }
trap 'internal POST "/internal/admin/notifications/email-failure-rate?rate=0" >/dev/null' EXIT
internal POST "/internal/admin/notifications/email-failure-rate?rate=1.0" | jq -c .
TOKEN=$(dev_token user-400)
SCREENING=$(first_screening); SEAT=$(free_seats "$SCREENING" 1)
ID=$(reserve "$TOKEN" "$SCREENING" "$SEAT" | jq -r .id)
step "Booking completes regardless of email failures"
wait_status "$TOKEN" "$ID" COMPLETED
step "Notification retrying (max 5 attempts, exponential backoff: ~1+2+4+8 s)"
for _ in $(seq 1 40); do
  S=$(internal GET "/internal/admin/notifications/reservation/$ID" | jq -r '.[0].status // "none"')
  echo "notification: $S"; [[ "$S" == "FAILED" ]] && break; sleep 2
done
step "Email provider healthy again: replay dead letters"
internal POST "/internal/admin/notifications/email-failure-rate?rate=0" >/dev/null
internal POST /internal/admin/notifications/replay-failed | jq -c .
sleep 3
internal GET "/internal/admin/notifications/reservation/$ID" | jq -c '.[0] | {status, attempts}'
