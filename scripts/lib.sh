#!/usr/bin/env bash
# Shared helpers for the demo scripts. Requires: curl, jq, openssl. Reads secrets from .env (never prints them).
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
if [[ ! -f "$ROOT/.env" ]]; then
  echo "Missing .env: run ./scripts/init-env.sh first" >&2; exit 1
fi
set -a; source "$ROOT/.env"; set +a
GATEWAY="${GATEWAY:-http://localhost:8080}"
PROVIDER="${PROVIDER:-http://localhost:8084}"
RESERVATION="${RESERVATION:-http://localhost:8082}"
NOTIFICATION="${NOTIFICATION:-http://localhost:8083}"
command -v jq >/dev/null || { echo "jq is required" >&2; exit 1; }

md5hex() { if command -v md5sum >/dev/null; then printf '%s' "$1" | md5sum | cut -d' ' -f1; else printf '%s' "$1" | md5 -q; fi; }
# Same as PostgreSQL md5('...')::uuid used by the seed migrations
seed_uuid() { local h; h=$(md5hex "$1"); echo "${h:0:8}-${h:8:4}-${h:12:4}-${h:16:4}-${h:20:12}"; }
b64url() { openssl base64 -A | tr '+/' '-_' | tr -d '='; }

# dev_token <subject-seed e.g. user-1|admin-1> [role]  -> HS256 JWT valid for 1h
dev_token() {
  local sub role now header payload sig
  sub=$(seed_uuid "$1"); role="${2:-USER}"; now=$(date +%s)
  header=$(printf '{"alg":"HS256","typ":"JWT"}' | b64url)
  payload=$(printf '{"sub":"%s","iss":"cinema-booking-dev","roles":["%s"],"iat":%d,"exp":%d}' "$sub" "$role" "$now" $((now + 3600)) | b64url)
  sig=$(printf '%s.%s' "$header" "$payload" | openssl dgst -sha256 -mac HMAC -macopt "key:$JWT_SECRET" -binary | b64url)
  echo "$header.$payload.$sig"
}

provider_admin() { # provider_admin <path> [json]
  curl -sS -X POST "$PROVIDER$1" -H "Authorization: Bearer $PAYMENT_PROVIDER_API_KEY" \
       -H 'Content-Type: application/json' ${2:+-d "$2"}
}
set_failure_mode() { provider_admin /admin/failure-mode "$1" | jq -c .; }
reset_failure_mode() { provider_admin /admin/reset >/dev/null; }

# first_screening -> id of the first upcoming screening (via the public search API)
first_screening() {
  curl -sS "$GATEWAY/api/v1/screenings?date=$(date -u -v+1d +%F 2>/dev/null || date -u -d tomorrow +%F)" | jq -r '.[0].id'
}
# free_seats <screeningId> <n> -> JSON array of n adjacent free seat ids, starting at a random free seat
# (availability is cached ~2 s in the search service, so random picks avoid racing earlier demo runs)
free_seats() {
  local ids count start
  ids=$(curl -sS "$GATEWAY/api/v1/screenings/$1/seats" | jq -c '[.seats[] | select(.available) | .seatId]')
  count=$(echo "$ids" | jq length)
  start=$(( RANDOM % (count > $2 ? count - $2 : 1) ))
  echo "$ids" | jq -c ".[$start:$start + $2]"
}
# reserve <token> <screeningId> <seatIdsJson> [paymentToken] -> response body (writes HTTP status to $LAST_STATUS_FILE)
reserve() {
  curl -sS -X POST "$GATEWAY/api/v1/reservations" -H "Authorization: Bearer $1" -H 'Content-Type: application/json' \
       -H "Idempotency-Key: demo-$(openssl rand -hex 8)" \
       -d "{\"screeningId\":\"$2\",\"seatIds\":$3,\"paymentToken\":\"${4:-tok_visa}\"}"
}
# wait_status <token> <reservationId> <status...> -> polls until the reservation reaches one of the statuses
wait_status() {
  local token="$1" id="$2"; shift 2
  for _ in $(seq 1 60); do
    s=$(curl -sS "$GATEWAY/api/v1/reservations/$id" -H "Authorization: Bearer $token" | jq -r .status)
    for want in "$@"; do [[ "$s" == "$want" ]] && { echo "$s"; return 0; }; done
    sleep 1
  done
  echo "timeout (last status: $s)"; return 1
}
step() { printf '\n\033[1m== %s\033[0m\n' "$*"; }
