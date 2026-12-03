// 020 C: fixed-arrival new payment admissions through the real Gateway.
// One iteration = one POST for a distinct, pre-assigned participation. No retry, sleep or result wait.
// The fixture (sessions, CSRF tokens, keys) is a Git-excluded local file; nothing secret is logged.
import http from 'k6/http';
import exec from 'k6/execution';
import { Counter, Rate } from 'k6/metrics';
import { SharedArray } from 'k6/data';

const RATE = Number(__ENV.RATE);
const WARMUP = __ENV.WARMUP || '2m';
const MEASURE = __ENV.MEASURE || '5m';
const WARM_COUNT = Number(__ENV.WARM_COUNT);
const VUS = Number(__ENV.VUS || 100);
const BASE = __ENV.BASE_URL;
const fixture = JSON.parse(open('/work/k6-fixture.local.json'));
const items = new SharedArray('items', () => fixture.items);
const sessions = new SharedArray('sessions', () => fixture.sessions);

const unexpected = new Rate('unexpected_errors');
const businessRejections = new Counter('business_rejections');
// constant-arrival-rate may start one iteration at a scenario's end boundary; it is never sent.
const beyondPlan = new Counter('beyond_plan_iterations');

function scenario(startTime, duration, cohort) {
  return { executor: 'constant-arrival-rate', rate: RATE, timeUnit: '1s', duration, startTime,
           preAllocatedVUs: VUS, maxVUs: VUS, exec: 'pay', tags: { cohort } };
}

export const options = {
  // Dynamic IDs never become metric labels: the URL tag is replaced by a fixed name and dropped.
  systemTags: ['status', 'method', 'name', 'scenario', 'expected_response', 'error_code'],
  scenarios: { warmup: scenario('0s', WARMUP, 'warmup'), measure: scenario(WARMUP, MEASURE, 'measure') },
  thresholds: {
    'http_req_duration{cohort:measure}': ['p(95)<500'],
    'unexpected_errors{cohort:measure}': ['rate<0.01'],
    dropped_iterations: ['count==0'],
  },
  summaryTrendStats: ['min', 'med', 'avg', 'p(90)', 'p(95)', 'p(99)', 'max', 'count'],
};

export function pay() {
  const name = exec.scenario.name;
  const sequence = name === 'warmup' ? exec.scenario.iterationInTest : WARM_COUNT + exec.scenario.iterationInTest;
  if (sequence >= items.length || (name === 'warmup' && sequence >= WARM_COUNT)) {
    beyondPlan.add(1);
    console.log(JSON.stringify({ s: sequence, c: name, beyond: true }));
    return;
  }
  const item = items[sequence];
  const session = sessions[item.b];
  const started = Date.now();
  const response = http.post(`${BASE}/api/participations/${item.p}/payment-attempts`, null, {
    headers: { Cookie: session.cookie, 'X-CSRF-TOKEN': session.csrf, 'Idempotency-Key': item.k },
    tags: { name: 'POST /api/participations/{id}/payment-attempts' },
    timeout: '5s',
  });
  let attempt = null, contract = false, code = null;
  if (response.status === 202) {
    try {
      const body = response.json();
      attempt = body.paymentAttemptId;
      contract = !!attempt && response.headers['Location'] === body.detailPath
        && response.headers['Cache-Control'] === 'no-store' && body.detailPath === '/api/payment-attempts/mine/' + attempt;
    } catch (error) { contract = false; }
  } else if (response.status >= 400 && response.status < 500 && response.body) {
    try { code = response.json().code || null; } catch (error) { code = null; }
    if (response.status === 409) businessRejections.add(1, { code: String(code) });
  }
  unexpected.add(!(response.status === 202 && contract));
  // Ledger line: sequence, cohort, status and times only. No cookie, CSRF or credential.
  console.log(JSON.stringify({ s: sequence, c: name, st: response.status, a: attempt, ok: contract,
    code, err: response.error_code || null, t0: started, ms: response.timings.duration }));
}

export function handleSummary(data) {
  return { '/work/k6-summary.json': JSON.stringify(data, null, 2) };
}
