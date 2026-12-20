# PSP simulator

A PSP that misbehaves on demand, so the payment state machine, PSP routing and unknown-outcome handling can be built and tested ([ADR 0008](../docs/adr/0008-one-psp-interface-simulator-first.md), specs [#62](https://github.com/stvijayanand/plumb/issues/62) and [#66](https://github.com/stvijayanand/plumb/issues/66)). It runs as a separate process with its own HTTP API, so timeouts and webhook delivery cross a real network hop. Docker Compose runs two instances, PSP A and PSP B, from one image.

The API is Plumb's own, shaped by `PspGateway`'s operations, not by any vendor's. Behaviour is deterministic: the happy path is the default, and failure scenarios are chosen by the test token a payment is created with (see [Scenario tokens](#scenario-tokens)). On top of that, an opt-in [chaos profile](#chaos) injects faults at random from a seed, so a drill replays exactly. State is kept in memory, so a restart loses everything. To Plumb that looks like a PSP with no record.

Daily settlement files and PSP fees are not built yet. They come in a later spec (#67).

## Run

```sh
docker compose up -d psp-a psp-b        # PSP A on localhost:8081, PSP B on localhost:8082
./gradlew :psp-simulator:bootRun        # one instance on localhost:8080, named psp-a
./gradlew :psp-simulator:test           # the simulator's own tests (no Docker needed)
```

Each instance is configured under `simulator.*` (defaults in [`psp-simulator.yml`](src/main/resources/psp-simulator.yml)), or by environment:

| Setting | Environment | Default | Meaning |
| --- | --- | --- | --- |
| `simulator.name` | `SIMULATOR_NAME` | `psp-a` | The PSP's name, in every answer and every PSP fact |
| `server.port` | `SERVER_PORT` | `8080` | One port for the PSP API, the admin API and health |
| `simulator.webhook.url` | `SIMULATOR_WEBHOOK_URL` | blank | Where PSP facts are POSTed. Blank: facts are recorded, not delivered |
| `simulator.webhook.secret` | `SIMULATOR_WEBHOOK_SECRET` | `whsec_dev_only` | HMAC signing secret (dev-only values) |
| `simulator.webhook.max-deliveries` | | `8` | Deliveries tried before a fact is marked undelivered |
| `simulator.webhook.initial-backoff` | | `1s` | Wait after the first failed delivery, doubled after each failure |
| `simulator.webhook.max-backoff` | | `5m` | Longest wait between two deliveries |
| `simulator.webhook.timeout` | | `5s` | How long one delivery waits for the receiver |
| `simulator.clock-start` | | `2027-01-04T15:00:00Z` (a Monday) | Where the simulated clock starts and where a reset puts it back |
| `simulator.ach-processing-days` | | `2` | Business days from an ACH submit or ACH refund to its success |
| `simulator.ach-failure-days` | | `1` | Business days from an ACH submit to its failure, for a failing-debit token |
| `simulator.ach-return-days` | | `2` | Business days from an ACH success to its return, or from an ACH refund's success to its failure |
| `simulator.authorization-expiry` | | `7d` | How long a card authorization lasts if not captured or voided (calendar time) |
| `simulator.step-up-timeout` | | `15m` | How long the PSP waits for the payer's step-up before giving up |
| `simulator.clock-owner-url` | `SIMULATOR_CLOCKOWNERURL` | blank | The clock owner's `GET` clock URL ([ADR 0015](../docs/adr/0015-core-owns-the-simulated-clock.md)), answering `{"now": ...}`. Blank: the instance keeps its own clock |
| `simulator.clock-owner-retry` | | `1s` | Wait between tries to reach the clock owner |
| `simulator.hang` | | `30s` | How long a timeout or in-flight scenario holds the call; longer than any client timeout |
| `simulator.retry-after` | | `1s` | The `Retry-After` of a 429 |

In Compose, both instances deliver to the orchestrator's webhook intake (`http://orchestrator:8080/webhooks/psp-a` and `.../psp-b`). `PSP_A_WEBHOOK_URL` and `PSP_B_WEBHOOK_URL` override them; a receiver on the host is `http://host.docker.internal:<port>/...`, and a blank value records facts without delivering them. If the image build fails with `PKIX path building failed`, see [`infra/docker/extra-ca/`](../infra/docker/extra-ca/README.md). Health is at `GET /actuator/health`.

## PSP API

Amounts are integer cents, and the only currency is `USD`: anything else is a 400. Mutating calls carry Plumb's attempt id (or refund id) in the body and the PSP idempotency key ([ADR 0007](../docs/adr/0007-api-idempotency-keys.md): `<attempt id>:<operation>`, `<refund id>:refund`) in an `Idempotency-Key` header.

| Call | Body | Success |
| --- | --- | --- |
| `POST /v1/card/authorize` | `attemptId`, `amount`, `currency`, `cardToken`, optional `authenticate` | 200 `authorized`; with `authenticate: true`, 202 `awaiting_step_up` |
| `POST /v1/card/capture` | `attemptId`, `amount`, `currency` | 200 `captured` |
| `POST /v1/card/void` | `attemptId` | 200 `voided` |
| `POST /v1/ach/submit` | `attemptId`, `amount`, `currency`, `bankAccountToken` | 202 `processing` |
| `POST /v1/ach/cancel` | `attemptId` | 200 `canceled` |
| `POST /v1/refunds` | `refundId`, `attemptId`, `amount`, `currency` | card: 200 `succeeded`; ACH: 202 `pending` |
| `GET /v1/payments/{attemptId}` | | 200 with the payment |
| `GET /v1/refunds/{refundId}` | | 200 with the refund |
| `GET /v1/capabilities/{card\|ach}` | | 200 with the method's capabilities |

A success answers `{psp, payment, fact}` (or `{psp, refund, fact}`). `payment` holds `attemptId`, `pspReference`, `method`, `state`, `amount`, `capturedAmount`, `refundedAmount` and `currency`. `fact` is the PSP fact the call caused, the same one its webhook carries. Queries answer `{psp, payment, facts}` (or `{psp, refund, facts}`) instead: `facts` is every fact emitted about the payment so far, its refunds' left out (or about the refund), in order, whatever happened to their webhooks, so a client can recover a fact whose webhook was dropped.

Every other answer is `{psp, error, ...}`, and each maps onto exactly one of ADR 0008's results:

| ADR 0008 result | Answer |
| --- | --- |
| `Completed(fact)` | 200 |
| `Pending(fact)` | 202 (ACH processing, ACH refund pending) |
| `ActionRequired(nextAction)` | 202 `{payment: {state: "awaiting_step_up"}, nextAction: "authenticate_payer"}`, with no fact |
| `Declined(soft \| hard, pspCode)` | 402 `{error: "declined", decline: "soft" \| "hard", pspCode}` |
| `Rejected(reason)` | 400 `{error: "invalid_request", reason}` for an invalid request; 409 `{error: "rejected", reason}` for a wrong state or a reused key |
| `NotExecutedRetry(after)` | 429 `{error: "retry_later", reason: "rate_limited" \| "key_in_flight"}` with `Retry-After` in seconds |
| `Unknown` | 500 `{error: "internal_error"}`, or no answer before the client's timeout |
| `NoRecord` (queries) | 404 `{error: "no_record"}`. A 404 for an unknown route has no `no_record` |

### Rules

- **Card:** one capture, up to the authorized amount (`capture_exceeds_authorized`, `already_captured`). Void only before capture (`already_captured`, `payment_voided`). Refunds only after capture (`not_captured`): partial and repeated, up to the captured amount less earlier refunds (`refund_exceeds_captured`). They complete at once.
- **Step-up:** an authorize with `authenticate: true` (and a token that doesn't decline) waits for the payer. The admin call `POST /admin/payments/{attemptId}/step-up` reports the payer's outcome: `passed` authorizes (*authorized*), `failed` fails the payment (*authentication failed*). With no outcome after `step-up-timeout` (15 minutes of simulated time), the PSP gives up with *authentication failed*. Capture and void wait for it (`awaiting_step_up`); after a failure they are `payment_failed`.
- **Authorization expiry:** an authorization not captured or voided within `authorization-expiry` (7 days, counted from the authorization) expires with an *expired* fact. Capture and void are then `authorization_expired`.
- **ACH:** submit answers `processing`, and *debit succeeded* follows two whole business days later, at the same time of day (`ach-processing-days`): a Monday 15:00 submit succeeds Wednesday 15:00, a Friday 15:00 submit Tuesday 15:00, and a weekend submit counts from the start of Monday. Cancel works until the end of the submit business day; after that it's `too_late_to_cancel`. A refund needs a succeeded debit (`debit_not_succeeded`), must be for the full amount (`partial_refund_not_supported`) and is allowed once (`already_refunded`). It stays pending for the same processing period. A returned debit can't be refunded (`debit_returned`); a failed one can't be canceled (`debit_failed`) or refunded (`debit_not_succeeded`).
- **ACH failures and returns** come from [tokens](#bank-account-tokens). A failing debit fails `ach-failure-days` (1) business day after submit, before it would succeed; a returned debit succeeds as usual, then returns `ach-return-days` (2) business days later. Both facts carry the Nacha code as `pspCode` and its category as `returnCategory`:

  | Code | Category |
  | --- | --- |
  | R01 | `insufficient_funds` |
  | R02, R03, R04 | `other` |
  | R10, R29 | `unauthorized` |

- **Business days** are weekdays on the simulated clock, in UTC, with no holidays (glossary). Something that happens at a weekend belongs to the start of the following Monday.
- **Other rejections:** `no_payment` (a mutating call for an attempt the PSP has never seen), `attempt_exists`, `refund_exists`, `payment_declined`, `already_voided`, `already_canceled`, `not_a_card_payment`, `not_an_ach_payment`.
- **Capabilities:** card `{partialCapture: true, partialRefund: true, cancelWindow: "none"}`. ACH `{partialCapture: null, partialRefund: false, cancelWindow: "end_of_submit_business_day"}`, where `null` means the capability doesn't apply.

### Idempotency

Per instance and per key:

- An answer from the operation (a success, a decline, or a 409 from the payment's state) is stored, and a resend with the same body gets it again without the operation running again.
- The same key with a different body, or on a different call, is a 409 `idempotency_key_reused`.
- A key whose first call is still in flight gets a 429 `key_in_flight` at once.
- A 400, a 429, a 500 without side effect and a `no_payment` 409 store nothing, so a resend runs the operation for real. `no_payment` isn't stored because the payment may still arrive: a capture sent too early succeeds when resent after the authorize.
- A body with a field the call doesn't know is a 400 `unknown_field`. So two requests under one key can't differ in a way the comparison misses.

## Webhooks

Every change to a payment or refund produces one PSP fact. That includes changes that were also answered synchronously. The fact types are `authorized`, `authentication_failed`, `captured`, `voided`, `expired`, `debit_processing`, `debit_succeeded`, `debit_failed`, `canceled`, `return`, `refund_pending`, `refund_succeeded` and `refund_failed`.

```json
{"psp": "psp-a", "eventId": "evt_3", "type": "captured", "attemptId": "att_1", "pspReference": "pay_1",
 "amount": 7500, "paymentAmount": 10000, "capturedAmount": 7500, "refundedAmount": 0,
 "currency": "USD", "occurredAt": "2027-01-04T15:00:00Z"}
```

`amount` is the size of this change. *Debit failed* and *return* facts add `pspCode` (`R01`) and `returnCategory` (`insufficient_funds`). *Refund failed* puts the amount back: its `refundedAmount` no longer counts the refund. `paymentAmount`, `capturedAmount` and `refundedAmount` are the payment's totals after it, so a receiver can apply a fact without calling back. Refund facts also carry `refundId`, and their `pspReference` is the refund's. `occurredAt` is simulated time. Event ids are unique per instance and never repeat within a process, even across resets. Two instances number independently, so a fact is identified by `(psp, eventId)`.

- **Signature:** the `Psp-Signature` header is `t=<unix seconds>,v1=<hex>`, where `v1` is the HMAC-SHA256 of `<t>.<body>` under the instance's secret, and `t` is the wall-clock time of the delivery.
- **Delivery:** at least once. A delivery that isn't answered with a 2xx is retried with exponential backoff on wall-clock time, up to `max-deliveries`. After that the fact is marked undelivered.
- **Reset:** a reset waits for a delivery in progress to finish, and drops every delivery still scheduled, so no fact from before a reset arrives after it.
- **Order:** facts are delivered in fact order, except that a retried fact arrives late, and the out-of-order scenario (or chaos) forces disorder.
- **Facts due later** (*authentication failed* on give-up, *expired*, *debit succeeded*, *debit failed*, *return*, ACH *refund succeeded* and *refund failed*) are emitted when the simulated clock passes their due time.

## Admin API

For tests, demos and drills. It is on the same port, under `/admin`.

| Call | Does |
| --- | --- |
| `GET /admin/clock` | `{psp, now}` |
| `POST /admin/clock/advance` `{"by": "P3D"}` | Moves the clock forward by an ISO-8601 duration. With a clock owner: 409 `clock_owned` |
| `POST /admin/clock/set` `{"to": "2027-01-11T00:00:00Z"}` | Moves the clock to a later instant; an earlier one is a 409. With a clock owner: 409 `clock_owned` |
| `POST /admin/clock/push` `{"to": "..."}` | The owner's push. Moves the clock to `to`, or, if the clock is already there or later, changes nothing |
| `POST /admin/payments/{attemptId}/step-up` `{"outcome": "passed" \| "failed"}` | The payer's step-up outcome. 409 `not_awaiting_step_up`, 404 `no_record` |
| `GET /admin/chaos` | `{psp, chaos}`: the profile in force, or `null` |
| `PUT /admin/chaos` | Sets the [chaos profile](#chaos) |
| `DELETE /admin/chaos` | Turns chaos off |
| `POST /admin/reset` | Clears payments, refunds, idempotency records, facts and the chaos profile; the clock goes back to its start (with an owner: to the owner's time) |
| `GET /admin/facts` | Every fact since the last reset, in fact order, with its delivery: `sending`, `delivered`, `undelivered`, `held`, `not_sent` or `dropped` |
| `GET /admin/facts/undelivered` | The facts whose delivery gave up |

Moving the clock applies every change that fell due on the way, in time order and each at its own time, and delivers their facts. A change can schedule the next one (a success schedules its return), and one move applies both if both fall due. The clock never moves backwards. Every move (advance, set, push) answers `{psp, now, emittedEventIds}`: the event ids of the facts it emitted, in order.

### One clock

[ADR 0015](../docs/adr/0015-core-owns-the-simulated-clock.md): the Java core owns simulated time. An instance with `clock-owner-url` set asks the owner for the time when it starts and after a reset, retrying every `clock-owner-retry` until the owner answers, and applies everything that fell due on the way. After that the owner pushes each advance. The instance refuses direct advances, so it can't run ahead. A push for a time it has passed is acknowledged and changes nothing, so the owner can retry a push safely. The push's `emittedEventIds` let the owner wait until those facts reach its inbox before running the day's jobs.

With no owner (the default, and how the simulator's own tests run) the instance keeps its own clock and admin API.

### Chaos

`PUT /admin/chaos` sets the profile. Absent fields are 0 or false:

```json
{"seed": 42, "latencyRate": 0.2, "latency": "PT2S",
 "timeoutAfterSuccessRate": 0.05, "errorWithEffectRate": 0.05, "errorWithoutEffectRate": 0.05,
 "dropWebhookRate": 0.02, "duplicateWebhookRate": 0.05, "outOfOrderWebhookRate": 0.05}
```

- **Call faults** fire, like scenario failures, on the first call for a PSP idempotency key only: a resend gets the true outcome. Latency delays the answer; the other three are the scenario failures of the same names. The three fault rates are exclusive and must add up to at most 1.
- **Webhook faults** apply per fact: dropped (recorded as `dropped`, never sent), duplicated (sent twice with one event id) or held until the payment's next fact. These rates must add up to at most 1 too.
- **Replay:** a generator seeded by `seed` makes two draws on every first call (latency, then fault) and one on every fact, whatever the outcome. So the same seed and the same calls in the same order give the same faults.
- **Scenario tokens take priority:** a token's failure on an operation replaces chaos's call fault, and a webhook token replaces chaos's webhook fault. The draws still happen, so the rest of the sequence doesn't shift.
- **"PSP A all timeouts":** `PUT /admin/chaos {"allTimeouts": true}` on PSP A takes it down in one call. Every PSP API call, queries included, hangs for `hang` and does nothing. `DELETE /admin/chaos` brings it back.

Chaos combines with the tokens that fix no failure, such as `bank_debit_failed_r01` with a timeout on submit or a 5xx without effect on cancel, so a debit can fail while Plumb is still submitting or canceling.

## Scenario tokens

The token a payment is created with (`cardToken` on authorize, `bankAccountToken` on submit) chooses its scenario for the payment's whole life. A failure scenario applies to one named operation on that payment and **fires on the first call for a PSP idempotency key only**: a resend with the same key gets the true outcome, which is how Plumb resolves an unknown outcome. Declines aren't failures: they're the true outcome and replay as such.

Token strings are an API: once published, they don't change meaning. In code they are defined in one place, [`Scenario.java`](src/main/java/plumb/pspsimulator/Scenario.java).

### Card tokens

| Token | What happens |
| --- | --- |
| `card_ok` | The happy path |
| `card_soft_decline` | Authorize answers 402 soft, `insufficient_funds`; the payment is `declined` |
| `card_hard_decline` | Authorize answers 402 hard, `do_not_honor`; the payment is `declined` |
| `card_duplicate_webhooks` | Every fact for the payment is delivered twice with the same event id |
| `card_out_of_order_webhooks` | The payment's first fact is held until its second, then both are delivered newest first (*captured* before *authorized*). A held fact is also released when the clock next moves, so a payment with only one fact still delivers it |
| `card_unrequested_void` | The contradiction scenario (design doc section 11, row 31): authorize answers 200 *authorized* as usual, then the PSP voids the authorization on its own and emits *voided*, a void Plumb never asked for. A capture or void sent after that is `payment_voided` |
| `card_timeout_after_<op>` | `<op>` is applied, stored and its fact emitted, then the answer is held for `hang`: the client times out |
| `card_5xx_without_effect_on_<op>` | `<op>` answers 500 having done nothing; nothing is stored |
| `card_5xx_with_effect_on_<op>` | `<op>` is applied, stored and its fact emitted, then answers 500; a query shows the applied state |
| `card_rate_limited_on_<op>` | `<op>` answers 429 with `Retry-After`, having done nothing |
| `card_in_flight_on_<op>` | `<op>` stays in flight for `hang`, then is applied and answers; a resend meanwhile gets 429 `key_in_flight` |

`<op>` is `authorize`, `capture`, `void` or `refund`. For example, `card_timeout_after_capture` authorizes normally and times out the capture.

### Bank account tokens

| Token | What happens |
| --- | --- |
| `bank_ok` | The happy path |
| `bank_duplicate_webhooks` | As `card_duplicate_webhooks` |
| `bank_out_of_order_webhooks` | As `card_out_of_order_webhooks` (*debit succeeded* before *debit processing*) |
| `bank_timeout_after_<op>` | As the card token |
| `bank_5xx_without_effect_on_<op>` | As the card token |
| `bank_5xx_with_effect_on_<op>` | As the card token |
| `bank_rate_limited_on_<op>` | As the card token |
| `bank_in_flight_on_<op>` | As the card token |

| `bank_debit_failed_<code>` | The debit fails `ach-failure-days` business days after submit, with *debit failed* and the code. `<code>` is `r01`, `r02`, `r03`, `r04`, `r10` or `r29` |
| `bank_returned_<code>` | The debit succeeds, then is returned `ach-return-days` business days later, with *return* and the code |
| `bank_refund_failed_after_success` | The debit succeeds; an ACH refund on it succeeds, then fails `ach-return-days` business days later with *refund failed* |

`<op>` is `submit`, `cancel` or `refund`.

## Beyond the spec

Three things here go beyond #62, each for a reason:

- **The `refund_pending` fact type.** #62 lists the fact types without it, but also asks for a fact for every change to a refund, and ADR 0008 gives an ACH refund the result `Pending(fact)`. An ACH refund's first change is to pending, so it gets a fact.
- **The `*_in_flight_on_<op>` tokens.** #62 asks that a key whose first call is still in flight gets a 429. An ordinary call finishes inside one lock, so nothing outside could see it in flight; these tokens hold the call open so a client (and the tests, which see only the HTTP surface) can.
- **`infra/docker/extra-ca/`.** Lets the image build on a machine whose antivirus or proxy inspects HTTPS. It changes nothing when empty.

## Tests

The tests treat the simulator's HTTP surface as a black box. They start the application on a random port and call the PSP API and admin API over real HTTP, with a client timeout shorter than the configured hang. A webhook receiver started by the test records the deliveries. No test calls the simulator's internal classes, so internal refactors don't break them.
