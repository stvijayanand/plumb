// Seeding: merchants and API keys through the admin API, then the returning payers'
// history, built by real card payments that go through (authorized, then captured by the
// capture worker) so the risk features consumer learns each payer's payment method and
// amounts from the payments topic, the same way it does in production.
import http from 'k6/http';
import { check, fail } from 'k6';
import exec from 'k6/execution';
import {
  BASE, MERCHANTS, RETURNING_PAYERS, HISTORY_PAYMENTS,
  merchantId, merchantKey, payerRef, payerFingerprint, payerMerchant, usualAmount,
  createPayment, payment,
} from './lib.js';

export const options = {
  scenarios: {
    history: {
      executor: 'shared-iterations',
      vus: Number(__ENV.SEED_VUS || 6),
      iterations: RETURNING_PAYERS,
      maxDuration: '30m',
    },
  },
  // setup() runs once, before the scenario.
  setupTimeout: '2m',
};

export function setup() {
  for (let m = 0; m < MERCHANTS; m++) {
    const res = http.post(
      `${BASE}/admin/merchants`,
      JSON.stringify({ merchantId: merchantId(m), tier: m % 2 === 0 ? 'new' : 'established', apiKey: merchantKey(m) }),
      { headers: { 'Content-Type': 'application/json' } },
    );
    if (!check(res, { 'merchant created or existing': (r) => r.status === 201 || r.status === 200 })) {
      fail(`merchant ${m}: HTTP ${res.status} ${res.body}`);
    }
  }
}

// One iteration is one returning payer: HISTORY_PAYMENTS card payments, one after another.
export default function () {
  const i = exec.scenario.iterationInTest; // global, not per VU
  for (let k = 0; k < HISTORY_PAYMENTS; k++) {
    const res = createPayment(
      payerMerchant(i),
      payment({ method: 'card', amount: usualAmount(i, k), payer: payerRef(i), country: 'US', fingerprint: payerFingerprint(i) }),
    );
    check(res, { 'history payment accepted': (r) => r.status === 201 });
  }
}
