# Plumb

Payment orchestration, double-entry ledger and real-time risk decisioning for a B2B billing platform that collects invoice payments from payers on behalf of merchants.

## Language

### Parties

**Platform**:
The business that operates Plumb, runs the payment rails and earns a fee on each payment.
_Avoid_: Operator, Plumb (when meaning the business)

**Merchant**:
A business that sends invoices through the platform and receives payouts of the funds collected for it.
_Avoid_: Seller, client, customer

**Payer**:
A business that pays a merchant's invoice through the platform.
_Avoid_: Customer, buyer, cardholder

**Payer reference**:
The merchant's own id for a payer, sent with a payment as `payer.reference`. Opaque to the platform and scoped to the merchant; the risk service counts a payer's attempts by it.
_Avoid_: Payer id, customer id

**Payment-method fingerprint**:
The PSP's stable id for a card or bank account, the same across tokens, sent with a payment as `payment_method.fingerprint`. The risk service counts a payment method's attempts by it, or by the PSP token when there is none.
_Avoid_: Card hash, token

**Agent of payee**:
The platform's role towards each merchant: it collects payments on the merchant's behalf under a written agreement, so a payer has paid the merchant once the platform receives the funds.
_Avoid_: Collection agent, intermediary

**Sponsor bank**:
The bank that holds the FBO account and gives the platform access to send ACH transfers.
_Avoid_: Partner bank, custodian

### Money held

**FBO account**:
The "for benefit of" bank account where funds owed to merchants are held, kept separate from the platform's own money.
_Avoid_: Platform cash, operating account

**Merchant payable**:
The amount the platform owes a merchant, split into an unsettled balance, a maturing balance and an available balance. It never goes below zero: a shortfall the merchant can't cover becomes due from merchant.
_Avoid_: Merchant balance, wallet

**Reversal**:
Money going back to the payer for a captured payment: a refund or a payer ACH return. A simulated chargeback moves no money in v1, so it isn't one yet.
_Avoid_: Clawback, chargeback (in v1), refund (when a payer ACH return is meant too)

**Due from merchant**:
What a merchant owes the platform after a reversal took more than the merchant's payable and risk reserve could cover, so the platform paid the difference from its own money.
_Avoid_: Negative balance, merchant debt, merchant receivable

**Waterfall**:
The order a reversal takes a merchant's money in when the payment's own money (its share of unsettled, its maturity bucket, or available) can't cover it: available, then maturing, then unsettled, then risk reserve. What's left becomes due from merchant.
_Avoid_: Cascade, fallback order

**Merchant losses**:
The platform's expense for amounts due from merchants that it has written off as unrecoverable.
_Avoid_: Bad debt, credit losses

**Risk reserve**:
Funds held back from a merchant's payouts to cover later refunds and chargebacks.
_Avoid_: Rolling reserve, holdback

**Reserve release**:
The move of risk reserve to available on its release date, 30 calendar days after the settlement that held it back, repaying due from merchant first.
_Avoid_: Reserve payout, reserve unlock

**Payout**:
A transfer of a merchant's available funds from the FBO account to the merchant's bank account.
_Avoid_: Settlement, disbursement

**Bank rail**:
The ACH-style bank transfer network that carries payouts from the FBO account to merchants' bank accounts; simulated in Plumb.
_Avoid_: Payout rail, bank network

**Payouts in transit**:
Funds already taken out of merchant payable for a payout that the bank has not yet confirmed as paid.
_Avoid_: Pending payouts, outgoing

**Payout return**:
A bank's rejection of a payout days after it was sent, which puts the funds back into merchant payable.
_Avoid_: Bounce, failed payout

**Unsettled balance**:
The part of a merchant's payable from captured payments that the PSP has not yet settled into the FBO account.
_Avoid_: Pending balance

**Maturing balance**:
The part of a merchant's payable from settled funds whose maturity date has not yet arrived, so it is not yet eligible for payout.
_Avoid_: Settled balance, delayed balance, pending balance

**Maturity date**:
The business day a capture's funds become eligible for payout: the capture's date plus its merchant tier's delay after capture, fixed when the capture posts.
_Avoid_: Eligibility date, payout date, release date

**Available balance**:
The part of a merchant's payable from settled funds past their maturity date, and the only part eligible for payout.
_Avoid_: Withdrawable balance, cleared balance, pending balance

**Bank fact**:
Something the bank rail reports as having already happened to a payout (accepted, rejected at submit, paid, returned, or no record), by notice or in answer to a status query. Like a PSP fact, it is applied, ignored or raised as a reconciliation break, never rejected.
_Avoid_: Bank event, bank callback

**Payout hold**:
A block on a merchant's payouts, placed by the merchant risk policy, that keeps the available balance in the FBO account.
_Avoid_: Freeze, payout block

**Business day**:
A weekday, Monday to Friday. Plumb's calendar has no bank holidays. Delays after capture count business days; windows such as the 30-day reserve release count calendar days.
_Avoid_: Banking day, working day

**Simulated clock**:
Plumb's one source of business time, shared by every part of the system. It stands still until advanced, so a demo or test can jump days ahead. Latency, locks and the backoff between resends of a call are measured in real time instead; the delay before an automatic retry is business time.
_Avoid_: Fake time, demo clock, system time

### Ledger

**Pending entry**:
A ledger entry that records an authorization hold. It is never edited and counts toward no balance a merchant can be paid from.
_Avoid_: Hold entry, provisional entry

**Posted entry**:
A final ledger entry, written at capture or at any later money movement, that changes balances.
_Avoid_: Committed entry, settled entry

**PSP clearing**:
The ledger account for what the PSP owes the platform: captures net of PSP fees and refunds, not yet settled into the FBO account. Reconciliation checks it against the PSP's own report.
_Avoid_: PSP receivable, customer receivable

**Margin sweep**:
The move of the platform's own share of a settlement (platform fee minus PSP fee) out of the FBO account into the platform's operating cash, posted with each settlement so the FBO account holds only merchant money.
_Avoid_: Fee withdrawal, revenue transfer

### Payments

**Attempt**:
One try at collecting a payment through the PSP. A payment has up to three attempts, each with its own PSP reference.
_Avoid_: Retry (when meaning the attempt itself), charge

**Automatic retry**:
A new attempt the platform opens by itself, on the simulated clock, after an attempt failed in a way that may be tried again (a card soft decline, an ACH R01), while the payment has counted attempts left. Meanwhile the payment is *retry scheduled*.
_Avoid_: Resend (that repeats one PSP call with the same key), reattempt

**Uncounted attempt**:
An attempt that closed without a PSP call because the platform, not the payer, could not go on: risk unavailable or both PSPs unavailable. It doesn't count toward the payment's three attempts, and the payment stays in *created* for the next one.
_Avoid_: Failed attempt, free retry

**Idempotency key**:
A key the client sends with a request so that retrying the same request has its effect only once.
_Avoid_: Request id, dedup key

**PSP**:
The payment service provider that authorizes, captures and settles card and ACH payments for the platform.
_Avoid_: Processor, acquirer, gateway

**Primary PSP**:
The PSP a payment method's attempts go to first. Another PSP takes an attempt only through failover.
_Avoid_: Default PSP, main PSP

**Pinned PSP**:
The PSP an attempt was routed to, right before its first PSP call. Every later call on the attempt, and every refund of what it captured, goes to that PSP, healthy or not. An attempt that made no PSP call has none.
_Avoid_: Current PSP, active PSP

**Failover**:
Routing a new attempt to a PSP other than its method's primary PSP because the primary is unhealthy. It never moves an attempt that already has a pinned PSP.
_Avoid_: Fallback (that is a risk outcome), rerouting, switchover

**PSP fact**:
Something the PSP reports as having already happened, by webhook or in answer to a status query. A fact is applied, ignored or raised as a reconciliation break, never rejected.
_Avoid_: PSP event (when meaning the fact itself), callback, notification

**Mandate**:
A payer's authorization for one merchant to debit its bank account by ACH, named by the bank account's PSP token. An unauthorized return code (the payer says it never authorized the debit) revokes it, and a revoked mandate blocks any later attempt or new payment with that token for that merchant.
_Avoid_: Authorization (that is the card hold), consent

**Reconciliation break**:
A PSP fact or bank fact that contradicts what the platform knows, so it can be neither applied nor ignored, or a PSP call the sweeper resends that the PSP rejects (an answer every later resend would get too). Nothing changes; it is recorded for a person to investigate. Two facts are applied and still raise one, because the money moved in a way the ledger can't undo by itself: a refund that fails after it succeeded, and a payer paid twice (a full refund and a payer ACH return of the same payment).
_Avoid_: Mismatch, exception, discrepancy (when meaning the recorded break)

**Unknown outcome**:
The result of a PSP call whose effect the platform can't know, such as a timeout. It is resolved only by a PSP fact, a "no record" answer from the PSP, or resending with the same key.
_Avoid_: Failed call, error, indeterminate

**Sweeper**:
The background worker that resumes a payment stuck waiting on the platform's next move for longer than the idempotency lock (an attempt with no risk outcome, a PSP call in flight, or an unknown outcome), so it resolves without waiting for the client. It asks the risk service again with the same attempt id, or queries the PSP and resends with the same key. It also cancels a payment left in *created* after an uncounted attempt that the client never retried, 7 days on.
_Avoid_: Reaper, janitor, retry job (automatic retries open a new attempt; the sweeper never does)

### Events

**Event**:
A published record of something that has already happened in Plumb, such as a payment changing state or a ledger entry being written. An event carries all the facts its consumers need.
_Avoid_: Message, notification, PSP fact (which comes from the PSP)

**Outbox**:
The record of events a service has committed but not yet published, kept alongside the changes that caused them.
_Avoid_: Event queue, publish log

**Inbox**:
The record of events or PSP facts a consumer has already handled, so a duplicate takes effect only once.
_Avoid_: Dedup table, processed log

**Dead-letter**:
An event a consumer couldn't process and has set aside so it can carry on, to be redriven once the cause is fixed.
_Avoid_: Poison message (when meaning the parked event), failed event

### Risk

**Risk decision**:
The risk service's answer for one attempt: approve, decline, review or step up.
_Avoid_: Risk score, risk result, verdict

**Risk outcome**:
What the platform acts on for one attempt: the risk decision, or the fallback when no decision arrived in time. It is set once and never changes.
_Avoid_: Final decision, risk decision (when a fallback may have been used)

**Step up**:
A risk outcome that has the PSP authenticate the payer before it authorizes a card. ACH has no step up at the PSP, so a step-up outcome holds an ACH payment for review instead.
_Avoid_: 3DS, challenge, SCA

**Review decision**:
An analyst's approve or decline of a payment held in review. Approve lets a card be captured or submits the ACH debit; decline voids the card or cancels the ACH payment.
_Avoid_: Manual review result, override

**Fallback**:
The risk outcome the platform sets for an attempt when the risk service gives no risk decision in time.
_Avoid_: Fail-open, fail-closed, default decision

**Fallback policy**:
One fixed version of the mapping from payment method and amount to a fallback. Every fallback names the fallback policy it was set under.
_Avoid_: Fail-open/closed rules, degraded rules

**Rule set**:
One fixed version of the payer risk rules, with their thresholds and actions and the score thresholds. Every risk decision names the rule set it was made under.
_Avoid_: Rules config, policy version, ruleset (when meaning the merchant risk policy)

**Reason code**:
A stable code recording why a risk outcome was reached: one for each rule that fired, one for the model's score band, or why the fallback was used.
_Avoid_: Decline code, reason, flag

**Feature snapshot**:
The facts about an attempt that the risk service's rules read when it decides: the request, the counts and history it looked up, and when it looked. A rule reads nothing else, so a logged snapshot is enough to re-run a decision.
_Avoid_: Feature vector, context, input

**Payer history**:
What the risk service has learned about a payer, within a merchant, from payments that went through (a card payment *captured*, an ACH payment *succeeded*): the payment methods they have paid with and a sample of their last 50 amounts. A declined or failed attempt adds nothing. The features consumer writes it from the `payments` topic, and a decision reads it into the feature snapshot.
_Avoid_: Payer profile, payer score, features

**Decision log**:
The risk service's permanent record of every risk decision it made: the attempt, the feature snapshot, the rule set, every rule's result, the reason codes and the decision. Asked again about a logged attempt, the service returns the logged decision. It holds each shadow decision too, apart from the risk decisions.
_Avoid_: Audit log, decision history, score log

**Replay**:
Re-running a logged risk decision's or shadow decision's rule set, and its fraud model if it had one, the versions named in its log entry, on the logged feature snapshot, and comparing the result with what was logged. A mismatch means the log row, the released rule set or the released model changed.
_Avoid_: Re-score, re-decide, backtest

**Velocity window**:
The span of wall-clock time, ten minutes, over which the risk service counts a payer's attempts, the payment methods they used and the attempts made with a payment method. The counts include the attempt being decided, and are recorded in the feature snapshot with the window.
_Avoid_: Rate limit, time bucket

**Payer activity**:
A payer's attempts and amounts, within a merchant, over the last hour, day and seven days of wall-clock time, and the time since their previous attempt. It includes the attempt being decided and is recorded in the feature snapshot. Only the fraud model reads it; the rules read the velocity window.
_Avoid_: Velocity (when meaning the longer windows), payer history (which holds only payments that went through)

**Champion**:
The rule set the risk service decides live attempts with. Only its decisions are enforced.
_Avoid_: Live model, production rules, incumbent

**Challenger**:
A rule set, with a fraud model or without, being tried against the champion on the same live attempts. At most one runs at a time, and making it the champion is a person's decision.
_Avoid_: Candidate (when meaning the configured one), test model, B variant

**Shadow decision**:
The challenger's answer for an attempt that has a risk decision, reached on that decision's logged feature snapshot and logged beside it. It is never enforced, and the API and live metrics never show it.
_Avoid_: Shadow score, dry run, simulated decision

**Fraud model**:
One released, frozen version of the trained model that scores an attempt's feature snapshot. Changing anything about it is a new version.
_Avoid_: ML model, classifier, risk model

**Fraud score**:
The fraud model's probability, 0 to 1, that an attempt is fraud. It comes with its top three contributions: the features that moved it most, each in log-odds.
_Avoid_: Risk score, rating

**Merchant risk policy**:
The deterministic rules that move merchants between tiers and escalation levels, based on the merchant's account age, its refund, chargeback and payer ACH return rates, and events such as a covered shortfall, a written-off debt or a payout return.
_Avoid_: Merchant scoring, merchant model, underwriting model

**Merchant tier**:
The class a merchant is placed in, new or established, that sets its default payout cadence, delay after capture and risk reserve. A new merchant graduates to established; there is no move back.
_Avoid_: Merchant level, risk band, merchant plan

**Escalation level**:
How far the merchant risk policy has tightened a merchant beyond its tier: normal, elevated (a raised risk reserve) or held (a payout hold). Independent of the merchant tier.
_Avoid_: Demotion, risk level, watchlist

**Policy decision**:
A recorded change to a merchant's tier or escalation level, made by the merchant risk policy or by an operator, with its reasons.
_Avoid_: Policy action, risk event
