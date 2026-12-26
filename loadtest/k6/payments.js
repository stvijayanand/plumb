// The measured traffic: genuine payers plus card-testing bursts, each at a constant arrival
// rate, so a slow response never slows the arrivals and hides the tail. Run once per
// (rate, duration) by run.py, which reads the latencies from the services' own metrics.
//
// Genuine payers (RATE per second):
//   5%  returning payers, who have a history: mostly usual amounts on their usual card,
//       some with an amount far above their median (AMOUNT_ANOMALY), some with a new
//       payment method for $1,500 (NEW_PAYMENT_METHOD_LARGE_AMOUNT), some with a card from
//       another country (GEO_MISMATCH).
//   95% first-time payers (a new payer and payment method each): 70% card, 30% ACH; 3% with
//       a foreign card, 3% a large amount (a new payment method, so it fires too).
// Card-testing bursts (RATE/50 per second, each 12 attempts in a row on one card): the
// velocity rules decline from the tenth attempt on.
import http from 'k6/http';
import { Counter } from 'k6/metrics';
import {
  MERCHANTS, RETURNING_PAYERS, RUN_ID,
  payerRef, payerFingerprint, payerMerchant, usualAmount,
  createPayment, payment, pick, int, uuid,
} from './lib.js';

const RATE = Number(__ENV.RATE || 50);
const DURATION = __ENV.DURATION || '60s';
const BURST_RATE = Math.max(0.1, RATE / 50);
const BURST_ATTEMPTS = 12;
const BURST_THRESHOLD = 10; // the velocity rules' limit (rules-v2): the 10th attempt on a card is declined

export const options = {
  scenarios: {
    genuine: {
      executor: 'constant-arrival-rate',
      rate: RATE, timeUnit: '1s', duration: DURATION,
      preAllocatedVUs: Math.ceil(RATE / 2), maxVUs: Math.max(100, RATE * 4),
      exec: 'genuine',
    },
    bursts: {
      executor: 'constant-arrival-rate',
      rate: Math.round(BURST_RATE * 10), timeUnit: '10s', duration: DURATION,
      preAllocatedVUs: 20, maxVUs: 200,
      exec: 'burst',
    },
  },
};

const sent = new Counter('lt_genuine_sent');
const accepted = new Counter('lt_genuine_2xx');
const busy = new Counter('lt_genuine_429_503');
const declined = new Counter('lt_genuine_402');
const rejectedOther = new Counter('lt_genuine_other');
const burstEarly = new Counter('lt_burst_before_threshold');
const burstEarlyDeclined = new Counter('lt_burst_before_threshold_declined');
const burstLate = new Counter('lt_burst_after_threshold');
const burstLateDeclined = new Counter('lt_burst_after_threshold_declined');

function genuineRequest() {
  const roll = Math.random();
  if (roll < 0.05) {
    const i = int(RETURNING_PAYERS);
    const m = payerMerchant(i);
    const kind = Math.random();
    const usual = usualAmount(i, 0);
    if (kind < 0.7) {
      return [m, payment({ method: 'card', amount: usual, payer: payerRef(i), country: 'US', fingerprint: payerFingerprint(i) })];
    }
    if (kind < 0.8) { // far above their median: AMOUNT_ANOMALY
      return [m, payment({ method: 'card', amount: 150000, payer: payerRef(i), country: 'US', fingerprint: payerFingerprint(i) })];
    }
    if (kind < 0.9) { // a payment method they have not paid with, large: NEW_PAYMENT_METHOD_LARGE_AMOUNT
      return [m, payment({ method: 'card', amount: 150000, payer: payerRef(i), country: 'US', fingerprint: `lt-fp-new-${uuid()}` })];
    }
    // a card from another country: GEO_MISMATCH
    return [m, payment({ method: 'card', amount: usual, payer: payerRef(i), country: 'US', fingerprint: payerFingerprint(i), cardCountry: pick(['GB', 'DE', 'CA']) })];
  }
  const m = int(MERCHANTS);
  const payer = `lt-new-${RUN_ID}-${uuid()}`;
  const method = Math.random() < 0.7 ? 'card' : 'ach';
  const large = Math.random() < 0.03;
  const amount = large ? 100000 + int(200000) : 5000 + int(35000);
  const foreign = method === 'card' && Math.random() < 0.03;
  return [m, payment({
    method, amount, payer, country: 'US', fingerprint: `${payer}-fp`,
    cardCountry: foreign ? pick(['GB', 'DE', 'CA']) : 'US',
  })];
}

export function genuine() {
  const [m, body] = genuineRequest();
  const res = createPayment(m, body);
  sent.add(1);
  if (res.status >= 200 && res.status < 300) accepted.add(1);
  else if (res.status === 402) declined.add(1);
  else if (res.status === 429 || res.status === 503) busy.add(1);
  else rejectedOther.add(1);
}

export function burst() {
  const payer = `lt-burst-${RUN_ID}-${uuid()}`;
  const m = int(MERCHANTS);
  for (let attempt = 1; attempt <= BURST_ATTEMPTS; attempt++) {
    const res = createPayment(m, payment({ method: 'card', amount: 1000, payer, country: 'US', fingerprint: `${payer}-fp` }));
    if (attempt < BURST_THRESHOLD) {
      burstEarly.add(1);
      if (res.status === 402) burstEarlyDeclined.add(1);
    } else {
      burstLate.add(1);
      if (res.status === 402) burstLateDeclined.add(1);
    }
  }
}
