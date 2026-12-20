#!/usr/bin/env bash
# Happy path: search -> seat map -> reserve (202) -> saga -> COMPLETED -> transitions -> notification
source "$(dirname "$0")/lib.sh"
TOKEN=$(dev_token user-1)
step "Search movies"
curl -sS "$GATEWAY/api/v1/movies?name=the" | jq -c '.items[0:3] | map({id, title})'
SCREENING=$(first_screening); echo "screening: $SCREENING"
SEATS=$(free_seats "$SCREENING" 2); echo "seats: $SEATS"
step "Reserve 2 seats"
RESP=$(reserve "$TOKEN" "$SCREENING" "$SEATS"); echo "$RESP" | jq -c '{id, status, totalMinor, currency}'
ID=$(echo "$RESP" | jq -r .id)
step "Wait for the payment saga"
wait_status "$TOKEN" "$ID" COMPLETED FAILED
step "State transitions"
curl -sS "$GATEWAY/api/v1/reservations/$ID/transitions" -H "Authorization: Bearer $TOKEN" | jq -r '.[] | "\(.fromStatus // "-") -> \(.toStatus)  \(.reason // "")"'
step "Notification (after outbox delivery)"
sleep 2
curl -sS "$NOTIFICATION/internal/admin/notifications/reservation/$ID" -H "X-Internal-Token: $INTERNAL_API_TOKEN" | jq -c .
