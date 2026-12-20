#!/usr/bin/env bash
# LOST_RESPONSE: the provider authorizes and commits, but the response never arrives.
# Reservation -> PAYMENT_UNKNOWN (not FAILED). The reconciler queries provider status -> COMPLETED, one charge.
# (In this mode the provider also delays its webhooks by 60 s; the late webhook is later ignored as a stale fact.)
source "$(dirname "$0")/lib.sh"
trap reset_failure_mode EXIT
set_failure_mode '{"mode":"LOST_RESPONSE","delayMs":3000,"operations":["AUTHORIZE"]}'
TOKEN=$(dev_token user-300)
SCREENING=$(first_screening); SEAT=$(free_seats "$SCREENING" 1)
ID=$(reserve "$TOKEN" "$SCREENING" "$SEAT" | jq -r .id); echo "reservation $ID"
step "Saga sees an ambiguous outcome"
wait_status "$TOKEN" "$ID" PAYMENT_UNKNOWN COMPLETED
reset_failure_mode
step "Provider truth (status lookup by merchant reference)"
curl -sS "$PROVIDER/v1/payments?merchantReference=$ID" -H "Authorization: Bearer $PAYMENT_PROVIDER_API_KEY" | jq -c .
step "Trigger reconciliation (normally scheduled)"
curl -sS -X POST "$GATEWAY/api/v1/admin/jobs/reconcile" -H "Authorization: Bearer $(dev_token admin-1 ADMIN)" | jq -c .
wait_status "$TOKEN" "$ID" COMPLETED
curl -sS "$GATEWAY/api/v1/reservations/$ID/transitions" -H "Authorization: Bearer $TOKEN" | jq -r '.[] | "\(.fromStatus // "-") -> \(.toStatus)  \(.reason // "")"'
step "Exactly one payment at the provider for this reservation"
curl -sS "$PROVIDER/admin/payments" -X GET -H "Authorization: Bearer $PAYMENT_PROVIDER_API_KEY" | jq "[.[] | select(.merchantReference==\"$ID\")] | length"
