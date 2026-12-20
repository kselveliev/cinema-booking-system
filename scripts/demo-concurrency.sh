#!/usr/bin/env bash
# 100 users race for the same seat at the same moment: exactly one 202, the rest 409.
source "$(dirname "$0")/lib.sh"
N="${1:-100}"
SCREENING=$(first_screening)
SEAT=$(free_seats "$SCREENING" 1)
echo "screening $SCREENING, seat $SEAT, $N concurrent users"
TMP=$(mktemp -d)
for i in $(seq 1 "$N"); do
  ( T=$(dev_token "user-$((i + 100))")
    curl -s -o /dev/null -w '%{http_code}\n' -X POST "$GATEWAY/api/v1/reservations" -H "Authorization: Bearer $T" \
      -H 'Content-Type: application/json' -H "Idempotency-Key: race-$i-$(openssl rand -hex 6)" \
      -d "{\"screeningId\":\"$SCREENING\",\"seatIds\":$SEAT}" > "$TMP/$i" ) &
done
wait
cat "$TMP"/* | sort | uniq -c
rm -rf "$TMP"
