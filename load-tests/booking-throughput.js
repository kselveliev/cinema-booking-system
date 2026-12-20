// Write path at 10x the estimated PEAK booking rate (1.2/s -> 12/s) for 1 minute, on distinct seats
// spread across many screenings (low contention). Measures create latency and end-to-end saga completion.
import http from 'k6/http';
import { check, sleep } from 'k6';
import { Trend, Counter } from 'k6/metrics';
import { BASE_URL, authHeaders, upcomingScreenings } from './lib.js';

const completion = new Trend('booking_saga_completion_ms', true);
const completed = new Counter('booking_completed');
const notCompleted = new Counter('booking_not_completed');

export const options = {
  scenarios: {
    bookings: {
      executor: 'constant-arrival-rate', rate: Number(__ENV.RATE || 12), timeUnit: '1s',
      duration: __ENV.DURATION || '1m', preAllocatedVUs: 40, maxVUs: 120,
    },
  },
  thresholds: {
    'http_req_duration{kind:create}': ['p(95)<500'],
    'checks{check:created}': ['rate>0.95'],
  },
};

export function setup() {
  let screenings = [];
  for (let d = 6; d <= 12; d++) screenings = screenings.concat(upcomingScreenings(d));
  return { screenings };
}

export default function (data) {
  const user = 1 + Math.floor(Math.random() * 1000);
  const screening = data.screenings[Math.floor(Math.random() * data.screenings.length)];
  const seats = http.get(`${BASE_URL}/api/v1/screenings/${screening}/seats`, authHeaders(user)).json().seats
    .filter((s) => s.available);
  if (seats.length === 0) return;
  const seat = seats[Math.floor(Math.random() * seats.length)].seatId;
  const start = Date.now();
  const res = http.post(`${BASE_URL}/api/v1/reservations`, JSON.stringify({ screeningId: screening, seatIds: [seat] }),
    Object.assign({ tags: { kind: 'create' } },
      authHeaders(user, { 'Idempotency-Key': `k6-tp-${__VU}-${__ITER}-${Date.now()}` })));
  // 409 is legitimate here (seat map is cached ~2 s, another VU may have just taken the seat)
  check(res, { created: (r) => r.status === 202 || r.status === 409 });
  if (res.status !== 202) return;
  const id = res.json().id;
  for (let i = 0; i < 40; i++) {
    sleep(0.25);
    const s = http.get(`${BASE_URL}/api/v1/reservations/${id}`, Object.assign({ tags: { kind: 'poll' } }, authHeaders(user)));
    const status = s.json().status;
    if (status === 'COMPLETED') { completion.add(Date.now() - start); completed.add(1); return; }
    if (['FAILED', 'EXPIRED', 'CANCELLED'].includes(status)) break;
  }
  notCompleted.add(1);
}
