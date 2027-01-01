#!/usr/bin/env bash
# Compose smoke test (#148): the real auth path. Brings the stack up, creates a card
# payment the real risk service approves, waits for the PSP to authorize it and the
# capture worker to capture it, then reads its decision from the risk service by
# attempt id. Leaves the stack running; the caller runs `docker compose down -v`.
set -euo pipefail

cd "$(dirname "$0")/../.."
ORCH=${ORCH:-http://localhost:8080}
RISK=${RISK:-http://localhost:8090}

docker compose up -d --build --wait --wait-timeout 600

merchant="smoke-$(date +%s)"
key="sk_smoke_$(date +%s)"
curl -fsS -X POST "$ORCH/admin/merchants" -H 'Content-Type: application/json' \
  -d "{\"merchantId\":\"$merchant\",\"tier\":\"new\",\"apiKey\":\"$key\"}" > /dev/null

# Warm the risk path first: the stack's first risk call (cold connections, a cold JVM)
# can miss the orchestrator's 100 ms deadline and take the RISK_TIMEOUT fallback. Its own
# payment method keeps these payments out of the velocity counts the checks below rely on.
warm=""
for i in $(seq 1 10); do
  warm=$(curl -fsS -X POST "$ORCH/payments" \
    -H "Authorization: Bearer $key" -H "Idempotency-Key: $(cat /proc/sys/kernel/random/uuid)" \
    -H 'Content-Type: application/json' \
    -d "{\"amount\":1000,\"method\":\"card\",\"pspToken\":\"card_ok\",\"invoiceReference\":\"inv-warm-$i\",\"payment_method\":{\"fingerprint\":\"fp-warm-$i\"}}" \
    | jq -r '.attempts[0].riskOutcome.fallback')
  [ "$warm" = false ] && break
  sleep 1
done
[ "$warm" = false ] || { echo "the risk service never answered within its deadline"; exit 1; }

created=$(curl -fsS -X POST "$ORCH/payments" \
  -H "Authorization: Bearer $key" -H "Idempotency-Key: $(cat /proc/sys/kernel/random/uuid)" \
  -H 'Content-Type: application/json' \
  -d '{"amount":12000,"method":"card","pspToken":"card_ok","invoiceReference":"inv-smoke"}')
payment_id=$(echo "$created" | jq -r .id)
echo "created payment $payment_id"

state=""
for _ in $(seq 1 60); do
  payment=$(curl -fsS "$ORCH/payments/$payment_id" -H "Authorization: Bearer $key")
  state=$(echo "$payment" | jq -r .state)
  [ "$state" = captured ] && break
  sleep 1
done
[ "$state" = captured ] || { echo "payment ended in '$state', not captured: $payment"; exit 1; }

attempt_id=$(echo "$payment" | jq -r '.attempts[0].id')
risk_outcome=$(echo "$payment" | jq -r '.attempts[0].riskOutcome | "\(.value) fallback=\(.fallback)"')
[ "$risk_outcome" = "approve fallback=false" ] || { echo "risk outcome was '$risk_outcome'"; exit 1; }

decision=$(curl -fsS "$RISK/v1/decisions/$attempt_id")
[ "$(echo "$decision" | jq -r .decision)" = approve ] || { echo "risk service logged: $decision"; exit 1; }
echo "ok: payment $payment_id captured; risk service logged $(echo "$decision" | jq -c '{decision, rule_set, reason_codes}') for attempt $attempt_id"

# The relay (#171) publishes that decision to risk.decisions.
published=""
for _ in $(seq 1 10); do
  events=$(docker compose exec -T kafka /opt/kafka/bin/kafka-console-consumer.sh \
    --bootstrap-server localhost:9092 --topic risk.decisions --from-beginning --timeout-ms 5000 2>/dev/null || true)
  if grep -qF "$attempt_id" <<< "$events"; then published=yes; break; fi
  sleep 1
done
[ -n "$published" ] || { echo "attempt $attempt_id's decision never reached risk.decisions"; exit 1; }
echo "ok: the decision for attempt $attempt_id is on risk.decisions"

# The shadow scorer (#174) then scores it, and the relay publishes the shadow decision too.
shadowed=""
for _ in $(seq 1 10); do
  events=$(docker compose exec -T kafka /opt/kafka/bin/kafka-console-consumer.sh \
    --bootstrap-server localhost:9092 --topic risk.decisions --from-beginning --timeout-ms 5000 2>/dev/null || true)
  if grep -F "$attempt_id" <<< "$events" | grep -qF '"role": "shadow"'; then shadowed=yes; break; fi
  sleep 1
done
[ -n "$shadowed" ] || { echo "attempt $attempt_id never got a shadow decision"; exit 1; }
echo "ok: attempt $attempt_id has a shadow decision on risk.decisions"

# Card-testing burst (#149): ten attempts with one payment method inside the velocity
# window; the payment-method rule counts them. The tenth is declined VELOCITY_EXTREME and the create answers 402 risk_declined.
for i in $(seq 1 10); do
  status=$(curl -sS -o /tmp/burst.json -w '%{http_code}' -X POST "$ORCH/payments" \
    -H "Authorization: Bearer $key" -H "Idempotency-Key: $(cat /proc/sys/kernel/random/uuid)" \
    -H 'Content-Type: application/json' \
    -d "{\"amount\":1000,\"method\":\"card\",\"pspToken\":\"card_burst\",\"invoiceReference\":\"inv-burst-$i\"}")
done
[ "$status" = 402 ] && [ "$(jq -r '.error // .code // empty' /tmp/burst.json)" = risk_declined ] \
  || { echo "tenth burst attempt: HTTP $status $(cat /tmp/burst.json), expected 402 risk_declined"; exit 1; }
echo "ok: tenth attempt of the burst ended risk_declined"

# Mismatched geography (#151): a card issued in GB for a payer in US is stepped up, so the
# payment ends awaiting step up, and the risk service logged GEO_MISMATCH for its attempt.
created=$(curl -fsS -X POST "$ORCH/payments" \
  -H "Authorization: Bearer $key" -H "Idempotency-Key: $(cat /proc/sys/kernel/random/uuid)" \
  -H 'Content-Type: application/json' \
  -d '{"amount":2000,"method":"card","pspToken":"card_ok","invoiceReference":"inv-geo","payer":{"reference":"payer-geo","country":"US","ip":"203.0.113.9"},"payment_method":{"fingerprint":"fp-geo","country":"GB"}}')
geo_id=$(echo "$created" | jq -r .id)
state=""
for _ in $(seq 1 30); do
  payment=$(curl -fsS "$ORCH/payments/$geo_id" -H "Authorization: Bearer $key")
  state=$(echo "$payment" | jq -r .state)
  [ "$state" = awaiting_step_up ] && break
  sleep 1
done
[ "$state" = awaiting_step_up ] || { echo "geo payment ended in '$state', not awaiting_step_up: $payment"; exit 1; }
geo_attempt=$(echo "$payment" | jq -r '.attempts[0].id')
decision=$(curl -fsS "$RISK/v1/decisions/$geo_attempt")
echo "$decision" | jq -e '.reason_codes | index("GEO_MISMATCH")' > /dev/null \
  || { echo "risk service logged no GEO_MISMATCH: $decision"; exit 1; }
echo "ok: payment $geo_id awaiting step up; risk service logged $(echo "$decision" | jq -c '{decision, reason_codes}')"
