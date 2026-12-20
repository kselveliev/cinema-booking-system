// Hot-screening contention: many users fight over the SAME 20 seats of one screening at once.
// Correctness, not speed: expected outcomes are 202 (won), 409 (lost) or 503 (shed when the pool is saturated);
// never 500, never a double booking.
// Run ./scripts/check-invariants.sh afterwards.
import http from 'k6/http';
import { check } from 'k6';
import { Counter } from 'k6/metrics';
import { BASE_URL, authHeaders, upcomingScreenings } from './lib.js';

const won = new Counter('booking_won');
const lost = new Counter('booking_conflict');
const shed = new Counter('booking_shed');            // 503 + Retry-After: deliberate load shedding
const unexpected = new Counter('booking_unexpected');

export const options = {
  scenarios: {
    burst: {
      executor: 'per-vu-iterations', vus: Number(__ENV.VUS || 200), iterations: 1, maxDuration: '1m',
    },
  },
  thresholds: { booking_unexpected: ['count==0'] },
};

export function setup() {
  const screenings = upcomingScreenings(Number(__ENV.DAY || 5));
  const screening = screenings[Math.floor(Math.random() * screenings.length)];
  const seats = http.get(`${BASE_URL}/api/v1/screenings/${screening}/seats`, authHeaders(1)).json().seats
    .filter((s) => s.available).slice(0, 20).map((s) => s.seatId);
  return { screening, seats };
}

export default function (data) {
  const user = 100 + __VU; // distinct users so the per-user booking rate limit is not what rejects them
  const seat = data.seats[__VU % data.seats.length];
  const res = http.post(`${BASE_URL}/api/v1/reservations`,
    JSON.stringify({ screeningId: data.screening, seatIds: [seat] }),
    authHeaders(user, { 'Idempotency-Key': `k6-contention-${__VU}-${Date.now()}` }));
  if (res.status === 202) won.add(1);
  else if (res.status === 409) lost.add(1);
  else if (res.status === 503) shed.add(1);
  else unexpected.add(1);
  check(res, { '202, 409 or 503': (r) => [202, 409, 503].includes(r.status) });
}

export function teardown(data) {
  console.log(`screening=${data.screening} contested seats=${data.seats.length}`);
}
