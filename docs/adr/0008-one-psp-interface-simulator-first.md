---
status: accepted
---

# One PSP interface shaped by the payment state machine, built against two simulators first

Plumb talks to every PSP through one Java interface, `PspGateway`, whose operations are the PSP calls of the [payment state machine](https://github.com/stvijayanand/plumb/issues/12), not any vendor's model. We build it first against two instances of our own PSP simulator, because only a simulator can produce on demand the failures the state machine exists for (timeout after success, duplicate and out-of-order webhooks, ACH returns days later) and only two PSPs make failover real. A Stripe test-mode adapter joins in phase 5 and must pass the same contract test suite: that is the proof that the abstraction holds against a real provider.

## Shape

- **Placement.** The simulator is a separate process with its own HTTP API and webhooks, so timeouts and webhook delivery cross a real network hop. Adapters (simulator, Stripe) are in-process modules of the orchestrator.
- **Operations.** Card `authorize / capture / void`, ACH `submit / cancel`, `refund`, `queryPayment`, `queryRefund`, and `capabilities(method)` (partial capture, partial refund, cancel window). Every call carries Plumb's attempt id (or refund id) and the per-attempt PSP idempotency key ([ADR 0007](0007-api-idempotency-keys.md)). Stripe's create-then-confirm stays inside its adapter, which stores the PaymentIntent id before confirming.
- **Lookup by attempt id.** Queries take Plumb's attempt id; each adapter maps it to its own reference. "No record of that request" is a required answer.
- **Step-up.** Payer authentication runs inside the PSP's authorize (3DS-style): `authorize(…, authenticate=true)` can return `ActionRequired`, which holds the payment in *awaiting step-up* until a PSP fact resolves it. This amends the state machine: *awaiting step-up* now follows the start of the authorize call. A payer who never completes step-up is the PSP's to end: the simulator gives up after 15 minutes on the simulated clock and sends *authentication failed*, so the payment fails and the attempt counts toward the cap; the stuck-payment sweeper backstops a lost fact. *(Amended by [Auth-path failure-mode table](https://github.com/stvijayanand/plumb/issues/22).)*

## Results and facts

Calls return a sealed result and never throw for PSP behaviour (exceptions mean bugs):

| Result | Meaning | State machine |
| --- | --- | --- |
| `Completed(fact)` | authorized, captured, voided, submitted, refunded | applies the fact |
| `Pending(fact)` | ACH processing, refund pending | applies; completion arrives as a fact |
| `Declined(soft \| hard, pspCode)` | business decline; the adapter maps codes to soft/hard | retry or fail per attempt rules |
| `Rejected(reason)` | nothing ran: invalid request or wrong PSP state | no change |
| `NotExecutedRetry(after)` | rate limit or in-flight conflict | retry with the same key |
| `Unknown` | timeout, reset, 5xx | enters the call's *_unknown* state |

Queries can also return `NoRecord`.

**PSP facts** arrive as webhooks. Each adapter normalises them (authorized, captured, expired, debit succeeded/failed, return, refund succeeded/failed, settled) into an inbox table with `UNIQUE(psp, psp_event_id)`; a worker hands them to the state machine, which applies, ignores or raises them as reconciliation breaks. Facts are applied as delivered, without re-fetching, since the state machine already tolerates duplicates and disorder. Query answers enter the same way. An ACH failure after success becomes one fact, `return(category, pspCode)`, with category *unauthorized* (revokes the mandate), *insufficient funds* (reinitiation allowed) or *other*. Stripe's ACH dispute and the simulator's R-codes both map to it.

## Outside the interface

- **Settlement.** Not part of `PspGateway`. Each PSP has a settlement source that writes one normalised daily file (gross, fee, net per PSP reference) for the Python reconciliation batch: the simulator writes it directly; the Stripe source builds it from BalanceTransactions, since the Reports API needs a live key.
- **PSP fees.** Plumb computes the expected fee from a fee schedule configured per PSP and method and posts it at capture; reconciliation raises a break when the reported fee differs.

## Routing and failover

PSP A and PSP B are two simulator instances with their own names, fee schedules and chaos profiles. The router picks a PSP when an **attempt** is created, primary first, and every later call on that attempt (capture, void, refund, query, resend of an unknown call) stays pinned to it: failover never moves an in-flight or unknown call, which could charge twice. Health is a per-PSP circuit breaker on the rolling rate of timeouts and 5xx; while it is open, new attempts go to the other PSP, and with both open the attempt ends before any PSP call with reason `PSP_UNAVAILABLE`, the API returns retryable `psp_unavailable`, and the attempt doesn't count toward the cap of 3, as with `risk_unavailable` in [ADR 0012](0012-risk-fallback-by-payment-group.md). *(Amended by [Auth-path failure-mode table](https://github.com/stvijayanand/plumb/issues/22).)* ACH routes only to PSPs that support it. Stripe can be configured as primary, but failover drills run on the simulators.

*Amended after [#136](https://github.com/stvijayanand/plumb/issues/136):* the router picks the attempt's PSP **after the risk check**, in T2 (the transaction that records the risk outcome), right before the PSP call, not when the attempt is created; an attempt that ends at risk (declined, or `RISK_UNAVAILABLE`) made no PSP call and has no PSP. An ACH payment held for review makes its PSP call only once an analyst approves it, so it is routed then, in the decision's transaction; declined in review, it has no PSP. Routing is configured as an ordered list of PSPs per method, primary first, and each PSP declares the methods it supports; the orchestrator doesn't start if a method has no PSP that supports it, or its routing names a PSP that is unknown or doesn't support it. Everything from T2 on stays pinned as above.

*Amended after [#137](https://github.com/stvijayanand/plumb/issues/137):* health is not a rolling rate. Each PSP has a consecutive-failure circuit breaker, the same kind as the risk call's ([ADR 0012](0012-risk-fallback-by-payment-group.md)), with its own `failure-threshold` and `open-for` (by default 5 and 10 s). It counts consecutive `Unknown` results (a timeout, a reset, a 5xx) across **every** call on the PSP: new attempts' calls, pinned calls (capture, void, cancel, refund, resend) and the sweeper's queries. Any other answer (completed, pending, declined, rejected, `NoRecord`, found) is a success and closes it, so the sweeper's successful queries close a recovered PSP's circuit and a backlog of stuck payments doesn't hold it open; `NotExecutedRetry` counts as neither. A failure while it is open changes nothing. Only the router consults the breaker: it skips a PSP whose circuit is open and takes the next eligible one in configured order, and a half-open circuit lets one new attempt through as its probe. A probe whose call is never sent (the attempt is lost between T2 and the call) doesn't hold the circuit half-open: once it has been out longer than any call can take (`open-for`, or twice the PSP timeout if that is longer), another probe is let through. Pinned calls go to their attempt's PSP whatever its circuit state. Each PSP's circuit state is exported as the metric `psp.circuit.state` (0 closed, 1 half-open, 2 open, tagged `psp`) and logged when it changes.

## Simulator

Deterministic by default: scenarios are chosen by magic values in the request, like Stripe's test cards (soft decline, timeout after authorize, R29 return after success, …). An opt-in, seeded **chaos profile** per instance, set by admin API, injects latency, timeout after success, 5xx with side effect, duplicate and out-of-order webhooks and partial settlement, so every drill replays exactly. It runs on the same simulated clock as the payout scheduler, which drives authorization expiry, settlement delay, ACH processing and return windows.

## Proof in phase 5

One Java contract suite covers every operation, result and fact type. It runs against the simulator adapter in CI and against the Stripe adapter on demand with sandbox keys. The Stripe adapter covers card (authorize, partial capture, void, refund, 3DS, expiry by webhook) and ACH (test bank accounts for success, insufficient funds, dispute after success). What test mode can't reach is listed, not faked: forcing an early authorization expiry, realistic ACH timing, ACH refund failing after success, and load (25 rps sandbox limit).

## Considered options

- **Stripe first.** Rejected: test mode can't inject failures, settles ACH instantly, caps at 25 rps, and one PSP means no failover.
- **A Stripe-shaped interface (intents and statuses).** Rejected: it ties the core to one vendor's model and leaks `requires_*` statuses into Plumb's state machine.
- **A second real PSP sandbox instead of two simulators.** Rejected: signup and contract friction, and it still can't produce chaos on demand.
