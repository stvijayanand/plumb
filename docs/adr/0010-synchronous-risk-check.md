---
status: accepted
---

# Risk is checked synchronously, before any PSP call, on both card and ACH

Every attempt is scored by the risk service **before** the orchestrator calls the PSP, and the payment waits for the answer up to a hard deadline. We chose this over authorizing first and scoring during a post-authorization hold. A decision that arrives after authorize is too late for step-up, which runs inside the PSP's authorize ([ADR 0008](0008-one-psp-interface-simulator-first.md)), and too late to stop card testers using our authorizations to find live cards. ACH leaves no real choice: submit is authorize and capture in one, so there is nothing to hold. The price is that the risk service's latency and availability are now part of the auth path.

## What each decision does

| Decision | Card | ACH |
| --- | --- | --- |
| Approve | authorize, then capture automatically | submit |
| Step up | authorize with `authenticate=true` | treated as review |
| Review | authorize, hold capture until an analyst decides | hold before submit until an analyst decides |
| Decline | stop, no PSP call | stop, no PSP call |

**Review is the only post-authorization hold.** Any other authorized card payment is captured in full at once by a background worker, not by the request: the API responds once authorize returns, and the client learns of the capture from the event or a `GET`. The same worker captures payments released by an analyst or by a passed step-up, when no create-payment request is waiting. Nothing in v1 triggers a partial or merchant-delayed capture, though the state machine allows partial capture.

## Budget and deadline

- **Budget:** risk decision p99 under 50 ms, measured server-side on the risk service's own span.
- **Deadline:** the orchestrator waits at most 100 ms and does not retry within the request. A retry doubles the worst case and adds load to a service that is already slow.
- **No answer by the deadline** means no decision. What happens then is the fallback, decided in [ADR: Fail-open vs fail-closed per rule](https://github.com/stvijayanand/plumb/issues/18).
- **Shadow scoring stays off the response path.** The risk service replies with the live decision first, then scores shadow candidates on the same feature snapshot.

## One risk outcome per attempt

The **risk decision** is the risk service's answer. The **risk outcome** is what the orchestrator acts on: that decision, or the fallback. The orchestrator commits the outcome with the state change, before the PSP call, and it never changes.

- A decision that arrives after the fallback was committed stays in the decision log and is not applied.
- The risk service is idempotent on attempt id: asked again, it returns the decision it logged. Crash recovery uses the committed outcome if there is one, and otherwise asks again. That is safe because no PSP call has been made. This amends the recovery rule in [ADR 0007](0007-api-idempotency-keys.md).
- Nothing is re-scored within an attempt, after step-up or after review. A new attempt is scored afresh.

## Considered options

- **Async with a post-auth hold (card).** It takes risk latency out of the API response, but that saves about 50 ms beside a much slower PSP call. It loses step-up, pays for authorizations it then voids, ties up the payer's credit, and delays every capture.
- **Async after submit (ACH).** Rejected: it races the PSP's cancel window, and losing the race means a debit we wanted to stop.
- **Hybrid: a sync decision plus a slower async second pass before capture.** Rejected for v1: two decisions per attempt complicate replay, every card capture would wait, and ACH gains nothing. It is the named upgrade if a model can't fit the budget.

## Consequences

- Consumers that act on a payment, such as the review queue, follow the risk outcome in `payments` events, not `risk.decisions`, which can contain decisions that were never applied.
- The orchestrator holds no database transaction or row lock open while it waits for risk.
- A synchronous check is only as good as its features. If velocity counters update only through Kafka, a burst of attempts can be scored before the first one is counted. Whether the risk service counts attempts in Redis during the call is left to the feature design.
