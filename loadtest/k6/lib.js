// Shared by seed.js and payments.js: the merchants, the payers and the requests.
//
// Everything is derived from indexes, so the measured run knows the payers the seeding
// step gave a history without a file passing between them.
import http from 'k6/http';

export const BASE = __ENV.BASE_URL || 'http://orchestrator:8080';
export const MERCHANTS = Number(__ENV.MERCHANTS || 4);
// Returning payers: payers with a history (three captured card payments each).
export const RETURNING_PAYERS = Number(__ENV.RETURNING_PAYERS || 3000);
export const HISTORY_PAYMENTS = 3;
export const RUN_ID = __ENV.RUN_ID || 'r0';

export const merchantId = (m) => `lt-merchant-${m}`;
export const merchantKey = (m) => `sk_loadtest_${m}`;
export const payerRef = (i) => `lt-payer-${i}`;
export const payerFingerprint = (i) => `lt-fp-${i}`;
export const payerMerchant = (i) => i % MERCHANTS;
// A returning payer's usual amount, in cents: $120 to $280.
export const usualAmount = (i, k) => 12000 + ((i * 37 + k * 1013) % 16000);

export function uuid() {
  const hex = '0123456789abcdef';
  let s = '';
  for (let i = 0; i < 36; i++) {
    if (i === 8 || i === 13 || i === 18 || i === 23) s += '-';
    else if (i === 14) s += '4';
    else s += hex[Math.floor(Math.random() * 16)];
  }
  return s;
}

export const pick = (list) => list[Math.floor(Math.random() * list.length)];
export const int = (n) => Math.floor(Math.random() * n);

/** POST /payments for merchant index m. */
export function createPayment(m, body) {
  return http.post(`${BASE}/payments`, JSON.stringify(body), {
    headers: {
      Authorization: `Bearer ${merchantKey(m)}`,
      'Content-Type': 'application/json',
      'Idempotency-Key': uuid(),
    },
    tags: { name: 'POST /payments' },
  });
}

export function payment({ method, amount, payer, country, fingerprint, cardCountry }) {
  return {
    amount,
    method,
    pspToken: method === 'card' ? 'card_ok' : 'bank_ok',
    invoiceReference: `inv-${uuid()}`,
    payer: { reference: payer, country, ip: `203.0.113.${1 + int(250)}` },
    payment_method: { fingerprint, country: cardCountry || country },
  };
}
