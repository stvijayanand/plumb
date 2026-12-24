---
status: accepted
---

# When the risk service doesn't answer, the fallback depends on the payment's group, not on each rule

The outline asked for fail-open or fail-closed **per rule**. But every rule runs inside the risk service, so when it is slow or down no rule runs and there is nothing to fail per rule. The orchestrator must choose the fallback alone, from what it already holds. We chose one versioned **fallback policy** in the orchestrator, keyed by payment method and amount: card attempts fall back to **step up**, ACH attempts are **approved up to a cap** and rejected above it. Step up keeps card testers out while a genuine payer still pays; ACH can fail open because most returns arrive before any payout leaves the FBO account.

## When the fallback applies

Only when the risk service gives no risk decision for an attempt: no answer within the orchestrator's 100 ms deadline, a connection error, a 5xx, an unreadable response, or an open circuit breaker. All are treated alike. If only the model fails, the risk service still decides on rules alone ([ADR 0011](0011-rules-first-most-restrictive-wins.md)); that is a risk decision, not a fallback. The fallback is committed as the attempt's risk outcome before any PSP call and is final ([ADR 0010](0010-synchronous-risk-check.md)).

## The policy

| Payment method | Amount | Fallback |
| --- | --- | --- |
| Card | any | step up |
| ACH | up to the cap (starting at $5,000) | approve |
| ACH | above the cap | reject, retryable |

- **Card that can't authenticate.** Under the fallback, a card whose authentication is unavailable (not enrolled, issuer down) is rejected, not authorized without authentication. Otherwise the fallback would let through exactly the cards a card tester uses.
- **A rejection is not a decline by risk.** The risk outcome is *decline* with reason code `RISK_UNAVAILABLE`; the payment API returns `risk_unavailable`, marked retryable, never `risk_declined`. As built, the risk outcome's reason code says why the fallback was used, as for every fallback (`RISK_TIMEOUT`, `RISK_ERROR`, `RISK_CIRCUIT_OPEN`), and `RISK_UNAVAILABLE` is recorded on the attempt as the reason it closed uncounted. *(Amended by [risk deadline, fallback and uncounted attempts](https://github.com/stvijayanand/plumb/issues/99).)* The attempt doesn't count toward the cap of 3 attempts: no PSP call was made and the payer did nothing wrong, so an outage can't use up an autopay's retries.
- **Reason codes** record why the fallback was used: `RISK_TIMEOUT`, `RISK_ERROR` or `RISK_CIRCUIT_OPEN`.
- **Circuit breaker.** After repeated failures the orchestrator opens a breaker and applies the fallback at once instead of waiting 100 ms per attempt; half-open probes detect recovery. *(The breaker is the same one each PSP has since [#137](https://github.com/stvijayanand/plumb/issues/137): a probe out longer than its open period is presumed lost and another is let through, and a failure reported while it is open changes nothing.)*
- **Versioned config.** The table and the ACH cap live in orchestrator config, changed only by pull request. Every fallback outcome records the policy version, and replaying it re-applies that version to the logged method and amount.

## Considered options

- **Degraded rules in the orchestrator** (a local amount cap or velocity count). Rejected: two rule sets in two languages that drift apart, a second thing to replay, and counters in the orchestrator.
- **Card fails open.** Rejected: card testers get through exactly when the velocity rules are down, and chargebacks arrive weeks later.
- **Card fails closed, or to review.** Rejected: closed fails every genuine card payer; review floods the queue past its ~2% target and ends in mass auto-voids at SLA expiry.
- **ACH fails closed entirely.** Rejected: it stops every autopay run during an outage, though returns usually land before payout (T+2 business days established, T+7 new).
- **A new outcome value such as *deferred*.** Rejected: every consumer of `payments` events would have to handle it; a decline with its own reason code and API error is enough.
- **Merchant tier as an input** (stricter for new merchants). Not chosen: payer risk is about the payer, and new merchants are already limited by the merchant risk policy's reserve and payout delay ([ADR 0002](0002-merchant-risk-rules-policy.md)). The named upgrade if fallback losses concentrate on new merchants.
- **A running limit on fallback approvals** (e.g. per merchant per day). Not chosen: it needs counters in the orchestrator. The payout delay, the reserve and an alert on the fallback rate bound the exposure.
- **A manual "force fallback" switch.** Not chosen: the game day stops the risk service itself, which also exercises the circuit breaker.

## Consequences

- **Auth-path success while the risk service is down**, the documented metric: card succeeds at the step-up pass rate; ACH succeeds up to the cap and is retryably rejected above it.
- **An alert on the fallback rate** (e.g. any fallback outcome for more than a minute) is the operator's control during an outage.
- **Fallback outcomes are never re-scored.** The feature snapshot of the moment is gone, so a later score couldn't be replayed. Fallback outcomes are flagged in `payments` events and the decision data; training and the cost curve must exclude them or treat them separately, and the model card says so.
