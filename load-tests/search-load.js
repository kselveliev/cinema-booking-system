// Read path at the estimated PEAK (≈58 RPS, docs/CAPACITY_ESTIMATION.md) for 2 minutes.
// Mix: 50% movie search, 30% screenings by date, 20% seat map (availability proxy to reservation-service).
import http from 'k6/http';
import { check } from 'k6';
import { BASE_URL, authHeaders, upcomingScreenings } from './lib.js';

const TERMS = ['the', 'night', 'iron', 'echo', 'mid', 'last', 'star', 'a'];

export const options = {
  scenarios: {
    reads: {
      executor: 'constant-arrival-rate', rate: Number(__ENV.RATE || 60), timeUnit: '1s',
      duration: __ENV.DURATION || '2m', preAllocatedVUs: 50, maxVUs: 200,
    },
  },
  thresholds: {
    http_req_failed: ['rate<0.01'],
    'http_req_duration{kind:search}': ['p(95)<300'],
    'http_req_duration{kind:screenings}': ['p(95)<300'],
    'http_req_duration{kind:seatmap}': ['p(95)<400'],
  },
};

export function setup() {
  return { screenings: upcomingScreenings(1).concat(upcomingScreenings(2)) };
}

export default function (data) {
  const user = 1 + Math.floor(Math.random() * 1000); // rate limits are per user: spread like real traffic
  const p = authHeaders(user);
  const r = Math.random();
  let res;
  if (r < 0.5) {
    const q = TERMS[Math.floor(Math.random() * TERMS.length)];
    res = http.get(`${BASE_URL}/api/v1/movies?name=${q}`, Object.assign({ tags: { kind: 'search' } }, p));
  } else if (r < 0.8) {
    const day = new Date(Date.now() + (1 + Math.floor(Math.random() * 7)) * 86400000).toISOString().slice(0, 10);
    res = http.get(`${BASE_URL}/api/v1/screenings?date=${day}`, Object.assign({ tags: { kind: 'screenings' } }, p));
  } else {
    const s = data.screenings[Math.floor(Math.random() * data.screenings.length)];
    res = http.get(`${BASE_URL}/api/v1/screenings/${s}/seats`, Object.assign({ tags: { kind: 'seatmap' } }, p));
  }
  check(res, { 'status 200': (x) => x.status === 200 });
}
