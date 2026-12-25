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
