#!/usr/bin/env bash
# Verifies booking invariants directly in reservation_db. Every query must return 0 rows/0.
source "$(dirname "$0")/lib.sh"
q() { docker compose -f "$ROOT/docker-compose.yml" exec -T postgres psql -U postgres -d "${DB:-reservation_db}" -tAc "$1"; }
check() { local r; r=$(q "$2"); printf '%-62s %s\n' "$1" "$([[ "$r" == "0" ]] && echo OK || echo "VIOLATION ($r)")"; }
check "seats confirmed for more than one reservation" \
  "SELECT count(*) FROM (SELECT screening_id, seat_id FROM reservation_seat WHERE confirmed GROUP BY 1,2 HAVING count(*) > 1) x"
check "BOOKED seats whose reservation is not COMPLETED" \
  "SELECT count(*) FROM screening_seat s JOIN reservation r ON r.id = s.reservation_id WHERE s.status='BOOKED' AND r.status <> 'COMPLETED'"
check "COMPLETED reservations without a CAPTURED payment" \
  "SELECT count(*) FROM reservation r JOIN payment p ON p.reservation_id = r.id WHERE r.status='COMPLETED' AND p.status <> 'CAPTURED'"
check "HELD seats owned by a terminal reservation" \
  "SELECT count(*) FROM screening_seat s JOIN reservation r ON r.id = s.reservation_id WHERE s.status='HELD' AND r.status IN ('FAILED','EXPIRED','CANCELLED','REFUNDED','COMPLETED')"
check "more than one payment per reservation" \
  "SELECT count(*) FROM (SELECT reservation_id FROM payment GROUP BY 1 HAVING count(*) > 1) x"
DB=payment_db check "provider: more than one non-declined payment per reference" \
  "SELECT count(*) FROM (SELECT merchant_reference FROM provider_payment GROUP BY 1 HAVING count(*) > 1) x"
# Cross-database check (no cross-DB SQL by design): every provider capture belongs to a COMPLETED reservation
captured=$(DB=payment_db q "SELECT merchant_reference FROM provider_payment WHERE status = 'CAPTURED' ORDER BY 1")
completed=$(q "SELECT id FROM reservation WHERE status = 'COMPLETED' ORDER BY 1")
orphans=$(comm -23 <(echo "$captured" | sed '/^$/d' | sort) <(echo "$completed" | sed '/^$/d' | sort) | wc -l | tr -d ' ')
printf '%-62s %s\n' "provider: CAPTURED payments without a COMPLETED reservation" "$([[ "$orphans" == "0" ]] && echo OK || echo "VIOLATION ($orphans)")"
