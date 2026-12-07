// k6 load test: customers placing orders. Runs on the compose network and calls the Order service directly
// (the gateway's per-user rate limit would otherwise throttle the test; the gateway is exercised by scripts/e2e.sh).
//
//   RATE=30 DURATION=30s PRODUCT=p-1 k6 run place-orders.js
import http from 'k6/http';
import { check, fail } from 'k6';
import { Counter } from 'k6/metrics';

const AUTH = __ENV.AUTH_URL || 'http://auth-service:8090';
const ORDER = __ENV.ORDER_URL || 'http://order-service:8080';
const RATE = Number(__ENV.RATE || 30);
const PRODUCT = __ENV.PRODUCT || 'p-1';
const USERS = Number(__ENV.USERS || 25);

export const options = {
  scenarios: {
    orders: {
      executor: 'constant-arrival-rate',    // fixed ARRIVAL rate (open model): slow responses do not slow the offered load
      rate: RATE, timeUnit: '1s', duration: __ENV.DURATION || '30s',
      preAllocatedVUs: 60, maxVUs: 400,
    },
  },
  dns: { ttl: '1s' },                       // re-resolve often: a restarted container (chaos suite) may get a new address
  thresholds: { unexpected_responses: ['count==0'] },
  summaryTrendStats: ['avg', 'med', 'p(90)', 'p(95)', 'p(99)', 'max'],
};

const confirmed = new Counter('orders_confirmed');
const failedClean = new Counter('orders_failed_clean');      // declined / out of stock: a correct, final "no"
const inProgress = new Counter('orders_in_progress');        // 202: saga still settling (recovery will finish it)
const unexpected = new Counter('unexpected_responses');

export function setup() {
  const run = `${Date.now()}`;
  const tokens = [];
  for (let i = 0; i < USERS; i++) {
    const r = http.post(`${AUTH}/auth/signup`, JSON.stringify({ email: `load-${run}-${i}@test.dev`, password: 'password123', clientId: 'ecommerce' }),
      { headers: { 'Content-Type': 'application/json' } });
    if (r.status !== 201) fail(`signup failed: ${r.status} ${r.body}`);
    tokens.push(r.json('accessToken'));
  }
  return { tokens };
}

export default function (data) {
  const token = data.tokens[(__VU + __ITER) % data.tokens.length];
  const res = http.post(`${ORDER}/orders`, JSON.stringify({ items: [{ productId: PRODUCT, quantity: 1 }] }), {
    headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${token}`, 'Idempotency-Key': `k6-${__VU}-${__ITER}-${Date.now()}` },
    tags: { name: 'POST /orders' },
  });
  if (res.status === 201) confirmed.add(1);
  else if (res.status === 409) failedClean.add(1);
  else if (res.status === 202) inProgress.add(1);
  else { unexpected.add(1); console.error(`unexpected ${res.status}: ${String(res.body).slice(0, 160)}`); }
  check(res, { 'valid order answer': (r) => [201, 202, 409].includes(r.status) });
}
