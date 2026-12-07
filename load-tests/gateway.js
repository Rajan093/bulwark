// k6: what does the API gateway cost, and does its per-user rate limit protect well-behaved users from a noisy one?
//
//   MODE=gateway  -> requests go through the gateway   (http://gateway:8000/api/orders)
//   MODE=direct   -> same requests straight to Order   (http://order-service:8080/orders), no rate limit: the baseline
//
// Two kinds of client run at the same time:
//   fair   : FAIR_USERS users, each well under the limit (FAIR_RATE requests per second each)
//   abuser : one user sending ABUSE_RATE requests per second, far over the limit
import http from 'k6/http';
import { Counter, Rate } from 'k6/metrics';

const MODE = __ENV.MODE || 'gateway';
const AUTH = __ENV.AUTH_URL || 'http://auth-service:8090';
const URL = MODE === 'gateway' ? (__ENV.GATEWAY_URL || 'http://gateway:8000') + '/api/orders' : (__ENV.ORDER_URL || 'http://order-service:8080') + '/orders';
const FAIR_USERS = Number(__ENV.FAIR_USERS || 20), FAIR_RATE = Number(__ENV.FAIR_RATE || 5), ABUSE_RATE = Number(__ENV.ABUSE_RATE || 100);
const DURATION = __ENV.DURATION || '30s';

export const options = {
  scenarios: {
    fair:   { executor: 'constant-arrival-rate', rate: FAIR_USERS * FAIR_RATE, timeUnit: '1s', duration: DURATION, preAllocatedVUs: 40, maxVUs: 200, exec: 'fair' },
    abuser: { executor: 'constant-arrival-rate', rate: ABUSE_RATE, timeUnit: '1s', duration: DURATION, preAllocatedVUs: 40, maxVUs: 200, exec: 'abuser' },
  },
  dns: { ttl: '1s' },
  thresholds: { 'http_req_duration{name:fair GET /orders}': ['max>=0'] },   // always true: makes k6 export the fair clients' own latency
  summaryTrendStats: ['avg', 'med', 'p(90)', 'p(95)', 'p(99)', 'max'],
};

const fair429 = new Counter('fair_got_429'), fairOk = new Counter('fair_ok'), fairOther = new Counter('fair_other');
const abuserOk = new Counter('abuser_ok'), abuser429 = new Counter('abuser_429'), abuserOther = new Counter('abuser_other');

function signup(run, tag) {
  const r = http.post(`${AUTH}/auth/signup`, JSON.stringify({ email: `gw-${run}-${tag}@test.dev`, password: 'password123', clientId: 'ecommerce' }), { headers: { 'Content-Type': 'application/json' } });
  if (r.status !== 201) throw new Error(`signup failed ${r.status} ${r.body}`);
  return r.json('accessToken');
}

export function setup() {
  const run = `${Date.now()}`, fair = [];
  for (let i = 0; i < FAIR_USERS; i++) fair.push(signup(run, `f${i}`));
  return { fair, abuser: signup(run, 'abuser') };
}

const get = (token, tag) => http.get(URL, { headers: { Authorization: `Bearer ${token}` }, tags: { name: tag } });

export function fair(data) {
  const r = get(data.fair[(__VU + __ITER) % data.fair.length], 'fair GET /orders');
  if (r.status === 200) fairOk.add(1); else if (r.status === 429) fair429.add(1); else fairOther.add(1);
}
export function abuser(data) {
  const r = get(data.abuser, 'abuser GET /orders');
  if (r.status === 200) abuserOk.add(1); else if (r.status === 429) abuser429.add(1); else abuserOther.add(1);
}
