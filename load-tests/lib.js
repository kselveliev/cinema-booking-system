// Shared helpers: dev JWT minting (HS256, same claims as scripts/dev-token.sh) and seed-id derivation.
import crypto from 'k6/crypto';
import encoding from 'k6/encoding';
import http from 'k6/http';

export const BASE_URL = __ENV.BASE_URL || 'http://localhost:8080';
const SECRET = __ENV.JWT_SECRET;

// Same as PostgreSQL md5('user-N')::uuid in the seed migrations
export function seedUuid(seed) {
  const h = crypto.md5(seed, 'hex');
  return `${h.slice(0, 8)}-${h.slice(8, 12)}-${h.slice(12, 16)}-${h.slice(16, 20)}-${h.slice(20)}`;
}

export function token(userN, role = 'USER') {
  if (!SECRET) throw new Error('JWT_SECRET env var is required');
  const now = Math.floor(Date.now() / 1000);
  const header = encoding.b64encode(JSON.stringify({ alg: 'HS256', typ: 'JWT' }), 'rawurl');
  const payload = encoding.b64encode(JSON.stringify({
    sub: seedUuid(`user-${userN}`), iss: 'cinema-booking-dev', roles: [role], iat: now, exp: now + 3600,
  }), 'rawurl');
  const sig = crypto.hmac('sha256', SECRET, `${header}.${payload}`, 'base64rawurl');
  return `${header}.${payload}.${sig}`;
}

export function authHeaders(userN, extra = {}) {
  return { headers: Object.assign({ Authorization: `Bearer ${token(userN)}`, 'Content-Type': 'application/json' }, extra) };
}

export function upcomingScreenings(daysAhead = 1) {
  const d = new Date(Date.now() + daysAhead * 86400000).toISOString().slice(0, 10);
  const res = http.get(`${BASE_URL}/api/v1/screenings?date=${d}`, authHeaders(1));
  if (res.status !== 200) throw new Error(`screenings lookup failed: ${res.status}`);
  return res.json().map((s) => s.id);
}

