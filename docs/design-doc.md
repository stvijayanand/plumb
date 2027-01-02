---
status: v1, accepted at the Phase 1 review
date: 2026-12-11
reviewed: 2026-12-11, peer review (the Phase 1 gate)
---

# Plumb design doc v1

Plumb is a payment orchestration and double-entry ledger service for a B2B billing platform, with a real-time risk decisioning layer in the authorization path. This RFC describes the whole system before any code is written. It is revised once after the build.

**How to read it.** The forks are decided in one-page ADRs under [`docs/adr/`](adr/). This doc gives each one a sentence and a link, and does not restate it. Decisions that have no ADR (the chart of accounts, both state machines, the latency budget, the failure-mode table, the merchant risk policy's thresholds) are written out here in full, because this doc is now where they live in the repo. Every term is defined in [`GLOSSARY.md`](../GLOSSARY.md). Section 15 lists everything still open.

**Contents**

1. [Problem](#1-problem)
2. [Goals and non-goals](#2-goals-and-non-goals)
3. [Architecture and the auth path](#3-architecture-and-the-auth-path)
4. [Money model](#4-money-model)
5. [Ledger](#5-ledger)
6. [Payments](#6-payments)
7. [Payer risk decisioning](#7-payer-risk-decisioning)
8. [Payouts and the merchant risk policy](#8-payouts-and-the-merchant-risk-policy)
9. [Events](#9-events)
10. [Auth-path latency budget](#10-auth-path-latency-budget)
11. [Failure modes](#11-failure-modes)
12. [Alternatives considered](#12-alternatives-considered)
13. [Deployment, cost and load testing](#13-deployment-cost-and-load-testing)
14. [Metrics, SLOs and build plan](#14-metrics-slos-and-build-plan)
15. [Open questions](#15-open-questions)
16. [Decision index](#16-decision-index)

---

## 1. Problem

A B2B billing platform sends invoices for its merchants and collects payment from their payers by card and ACH. To do that it has to answer two questions on every payment, and get both right:

- **Can the money move correctly?** Every payment, refund, settlement and payout must be recorded once, in a ledger that always balances, even when the PSP times out after succeeding, webhooks arrive twice or out of order, and clients retry.
- **Should the money move at all?** Card testers and fraudulent payers must be stopped in real time, inside a latency budget, without blocking genuine payers, and the platform must limit what it loses when a merchant turns bad after being paid.

The platform earns a fee on each payment and holds merchant funds between collection and payout, so it carries the risk on both sides: payers who reverse payments, and merchants who can't cover those reversals.

Plumb is also a portfolio project for a Staff-level payments and risk role. It exists to show money-movement correctness (double-entry ledger, idempotency, reconciliation), distributed-systems handling (outbox, unknown outcomes, failover), stack range (Java core, Python risk), risk accountability (real-time decisions, shadow mode, a cost model for fraud vs false declines) and judgment (this doc, the ADRs, failure drills and measured trade-offs).

## 2. Goals and non-goals

### Goals

- Card and ACH payments: authorize, capture, refund, void, and failed-payment attempts (up to three per payment).
- A double-entry ledger that is the single source of truth for balances. Zero entries that don't sum to zero, and zero duplicate charges under concurrent retries, both enforced and property-tested.
- Real-time payer risk decisions in the auth path (approve, decline, review, step up): rules at launch, one model added after shadow mode, with reason codes and exact replay of any past decision.
- A manual review queue whose outcomes become training labels, alongside simulated chargebacks that arrive weeks later.
- Payouts as a first-class flow over a simulated bank rail, with a tiered schedule, a risk reserve and a deterministic merchant risk policy.
- Daily reconciliation of the ledger against the PSP settlement file and the sponsor bank's FBO balance file, plus light compliance monitoring.
- Observability, SLOs, load tests and two game days, run on a stack that costs almost nothing when idle.

### Non-goals

- Real card data. Only PSP test tokens and synthetic data, so Plumb stays outside PCI scope.
- A polished payer- or merchant-facing UI. A thin ops console for the review queue is enough.
- Multi-currency and FX; real-time rails (RTP, FedNow); the chargeback and dispute lifecycle in the ledger; graph features for fraud rings; a merchant risk model. All stretch goals.
- Merchant onboarding, KYB and bank-account verification. The merchant's payout account comes from seed data and is treated as verified ([ADR 0005](adr/0005-fbo-funds-as-agent-of-payee.md)).
- Production-grade availability. One instance, no replication ([ADR 0003](adr/0003-single-instance-demo-deployment.md)).
- Legal analysis. The money-transmission framing is a design assumption, not advice.

## 3. Architecture and the auth path

The orchestrator owns every payment's state, and nothing moves until the risk service has answered or its deadline has passed. Everything downstream of the event stream is asynchronous, so review, reconciliation and training never slow the auth path.

```mermaid
flowchart LR
  client[Billing API client] -->|Idempotency-Key| orch[Payment orchestrator]
  orch -->|attempt, ≤100 ms| risk[Risk decision service]
  risk --- redis[(Redis online features)]
  orch -->|PspGateway| psp[PSP simulator A / B<br/>Stripe test mode in phase 5]
  psp -->|webhooks: PSP facts| orch
  orch --> pg[(Postgres: payments, ledger journal,<br/>payouts, idempotency, outbox)]
  pg -->|outbox relay| kafka{{Kafka}}
  risk -->|own outbox| kafka
  kafka --> review[Review queue + console]
  kafka --> recon[Reconciliation + monitoring]
  kafka --> train[Feature pipeline, training, shadow mode]
  payouts[Payouts + merchant risk policy] --- pg
  payouts -->|ACH credits| bank[Bank rail simulator]
```

### Components

| # | Component | Language | Owns |
| --- | --- | --- | --- |
| 1 | Payment orchestrator | Java | Payment API, idempotency keys, the payment state machine, PSP routing and failover, the capture worker, the stuck-payment sweeper, the fallback policy |
| 2 | Double-entry ledger | Java | Journal, accounts, balance rows, posting logic and invariants. The only code that writes entries |
| 3 | Risk decision service | Python | Rules, scoring, decision log with reason codes, replay, shadow scoring |
| 4 | Review queue and ops console | Python / TS | Holds on card capture and ACH submit until an analyst decides, SLA timer, labels |
| 5 | Reconciliation and monitoring | Python batch | Settlement matching, FBO checks, break classification, compliance rules |
| 6 | PSP simulator | Java | Two instances; deterministic scenarios plus seeded chaos; daily settlement files |
| 7 | Payouts and merchant risk policy | Java | Payout scheduler and state machine, maturation run, bank rail simulator, merchant risk policy |

Components 1, 2 and 7 share one Postgres database, so a ledger posting, the state change that caused it and its outbox row commit in one transaction ([ADR 0004](adr/0004-postgres-ledger-journal.md), [ADR 0009](adr/0009-transactional-outbox-to-kafka.md)). The risk service has its own database and outbox.

### Create payment, step by step

1. **Ingress.** Validate the request; a missing `Idempotency-Key` is a 400.
2. **T1.** Claim the idempotency key and insert the payment in *created*, in one transaction ([ADR 0007](adr/0007-api-idempotency-keys.md)).
3. **Risk call.** No transaction or row lock is held. The orchestrator waits up to 100 ms ([ADR 0010](adr/0010-synchronous-risk-check.md)).
4. **T2.** Commit the attempt's risk outcome (the risk decision, or the fallback from [ADR 0012](adr/0012-risk-fallback-by-payment-group.md)) and the new state. The outcome never changes after this. An attempt going on to a PSP call is routed here, and stays with that PSP ([ADR 0008](adr/0008-one-psp-interface-simulator-first.md)); an ACH payment held for review is routed when an analyst approves it, right before its submit.
5. **PSP call.** Card authorize (with `authenticate=true` for step up) or ACH submit, through `PspGateway` ([ADR 0008](adr/0008-one-psp-interface-simulator-first.md)). Declined attempts make no PSP call.
6. **T3.** Apply the PSP result through the shared apply-PSP-fact function: new state, the pending entry (card only), the outbox row and the saved response.
7. **Reply.** An approved card payment is then captured in full by a background capture worker, not by the request. The client learns of the capture from the event or a `GET`.

| Risk decision | Card | ACH |
| --- | --- | --- |
| Approve | authorize, then capture automatically | submit |
| Step up | authorize with `authenticate=true` | treated as review |
| Review | authorize, hold capture until an analyst decides | hold before submit until an analyst decides |
| Decline | stop, no PSP call | stop, no PSP call |

## 4. Money model

### Three parties and the FBO account

The platform collects invoice payments from payers on behalf of merchants and earns a fee on each one. It holds merchant funds in an FBO account at a sponsor bank, as each merchant's agent of payee, so a payer has paid the merchant once the platform has the funds. This is framed against FinCEN's payment processor exemption and the agent-of-payee exemption in the CSBS model law; **it is a design assumption, not a legal conclusion** ([ADR 0005](adr/0005-fbo-funds-as-agent-of-payee.md)).

**The buy option.** A real early-stage company would probably use Stripe Connect, where a licensed money transmitter holds the balances and runs payouts. Plumb builds the arrangement itself because the ledger, settlement and payouts are what it exists to show, and Connect hides them.

Consequences that shape everything below:

- **A payer has paid at capture** (or ACH *succeeded*). Invoice state belongs to the billing platform. A payout return, a payout hold or the platform failing never reopens an invoice; payer-side reversals may.
- **The FBO account holds only merchant money.** The margin sweep moves the platform's share out at each settlement.
- **No merchant is funded by another merchant's money.** When a merchant can't cover a reversal, the platform tops up the FBO account from operating cash in the same entry ([ADR 0006](adr/0006-negative-balance-policy.md)).
- **Payouts go only over ACH to the merchant's own bank account on file.**

### Merchant payable

A merchant's payable is split into real ledger accounts, and every move between them is a posted entry ([ADR 0001](adr/0001-unsettled-and-available-ledger-sub-accounts.md), [ADR 0014](adr/0014-maturing-sub-account-enforces-payout-delay.md)):

```
capture ──► unsettled ──settlement──► maturing ──maturation run──► available ──payout──► payouts in transit ──paid──► (out of FBO)
                              └─holdback─► risk reserve ──release after 30 days──► available
```

Only available is eligible for payout, so the payout amount is one balance row read under a lock. Every merchant payable account carries `CHECK (balance >= 0)`; a shortfall becomes due from merchant instead.

### Chart of accounts

Decided in [Chart of accounts and worked postings for every flow](https://github.com/stvijayanand/plumb/issues/3), extended by ADRs 0006 and 0014.

| Account | Owner | Type | Holds |
| --- | --- | --- | --- |
| PSP clearing | platform, one per PSP | asset | What the PSP owes: captures net of PSP fees and refunds, not yet settled. Reconciled against the PSP's own report |
| FBO cash | platform | asset | Money in the FBO account. Equals the merchant money held in it |
| Operating cash | platform | asset | The platform's own bank account. Receives the margin sweep, funds top-ups |
| Platform fee revenue | platform | revenue | Platform fee, earned at capture |
| PSP fee expense | platform | expense | PSP fee, absorbed by the platform, recognized at capture |
| Due from merchant | per merchant | asset | What a merchant owes after a shortfall the platform covered |
| Merchant losses | per merchant | expense | Due-from-merchant amounts written off |
| Unsettled | per merchant | liability | Captured, not yet settled by the PSP |
| Maturing | per merchant | liability | Settled, maturity date not yet reached; tracked as per-date maturity buckets |
| Available | per merchant | liability | Settled and matured. The only balance a payout draws from |
| Risk reserve | per merchant | liability | Holdback owed to the merchant, released after 30 days |
| Payouts in transit | per merchant | liability | Taken out of available for a payout the bank hasn't confirmed as paid |

### Worked postings

Example: $1,000 card payment, platform fee 4% ($40), PSP fee 3% ($30), new merchant (10% reserve). The [prototype](https://github.com/stvijayanand/plumb/blob/prototype/chart-of-accounts/ledger/PROTOTYPE-postings.html) walks ten flows; ADR 0014 supersedes its settlement and holdback rows, which are shown here as they now stand.

| Flow | Dr | Cr | Amount |
| --- | --- | --- | --- |
| Card authorization (**pending** entry) | PSP clearing | Unsettled | 1,000 |
| Capture: closes the pending entry, posts | PSP clearing | Unsettled | 1,000 |
| — platform fee | Unsettled | Platform fee revenue | 40 |
| — PSP fee | PSP fee expense | PSP clearing | 30 |
| Partial capture ($600) | as capture, for 600, fees 24 / 18; remainder lapses | | |
| Void or authorization expiry | closes the pending entry, posts nothing | | |
| ACH debit succeeded | no pending entry; capture and fee entries as above | | |
| PSP settlement | FBO cash | PSP clearing | 970 |
| — per merchant in the line, one entry | Unsettled 960 | Risk reserve 96, Maturing 864 | 960 |
| — margin sweep | Operating cash | FBO cash | 10 |
| Maturation run, on the maturity date | Maturing | Available | 864 |
| Reserve release, 30 days after settlement | Risk reserve | Available | 96 |
| Refund | wherever the payment's money is (unsettled, maturing or available), then the waterfall | PSP clearing | refund |
| Payout initiated | Available | Payouts in transit | whole available |
| Payout sent | nothing (money still in FBO) | | |
| Payout paid | Payouts in transit | FBO cash | payout |
| Payout returned before paid, or rejected at submit | Payouts in transit | Available | payout |
| Payout returned after paid | FBO cash | Available | payout |

Rules from the same decisions:

- The pending leg is gross only; fees post at capture, so PSP clearing always equals the PSP's own balance net of its fee. Total unsettled differs from what the PSP owes by the platform margin on unsettled payments ($960 vs $970).
- Settlement posts one entry per settlement line, whether it covers one capture or a batch: the FBO line for the net with the margin sweep, then one entry per merchant from the line's items (`settlement:<line id>:<merchant id>`). A batch line without item detail can't post and is a reconciliation break. A negative batch net flips the FBO line.
- Refunds keep both fees. Holdback is the reserve percentage of what the capture still holds in unsettled when it settles: what it put into the payable, net of the platform fee and of what refunds and payer ACH returns took from it (same-batch ones included), never below zero, and fixed per capture.
- A capture whose maturity date has already passed when settlement lands (common for ACH, whose settlement waits out the return window) is credited straight to available.

### Shortfalls

Reversals (refunds, payer ACH returns) are never refused for lack of funds. Each takes from wherever its payment's money is, then **available → maturing → unsettled → risk reserve**, and the rest becomes **due from merchant**, with Dr FBO cash / Cr operating cash for the same amount in the same entry. Later credits repay it first (settlement before it reaches maturing, reserve releases, payout returns); after 5 business days the platform debits the merchant's bank account; after a failed debit or 60 days it writes the balance off to merchant losses ([ADR 0006](adr/0006-negative-balance-policy.md)). Simulated chargebacks post nothing in v1.

**Bank-side exposure is bounded by a day.** The ledger books a top-up at once, but the real FBO balance can be short between the PSP netting a refund and that day's net funding transfer from operating cash.

### Identities the system checks

| Identity | Checked by |
| --- | --- |
| Every entry's lines sum to zero, and every entry has at least two lines | Deferred constraint trigger at commit; property tests |
| Each balance row equals the sum of its lines | Property test; nightly check |
| FBO cash = Σ(available + maturing + risk reserve + payouts in transit) | Reconciliation (ledger check). Holds once the PSP has netted each refund; the gap in between is a named timing term (open) |
| Ledger FBO cash = the sponsor bank's daily balance file | Reconciliation (bank check) |
| PSP clearing = the PSP's own report | Reconciliation, from the daily settlement file |
| Each merchant's maturity buckets sum to its maturing balance | Reconciliation |
| PSP clearing, unsettled and payouts in transit return to zero once everything has settled and been paid out | Walkthroughs; property tests |

## 5. Ledger

The ledger is a Postgres journal that copies TigerBeetle's data model, not TigerBeetle itself, so a posting commits with the payment state and the outbox row ([ADR 0004](adr/0004-postgres-ledger-journal.md); [research](https://github.com/stvijayanand/plumb/blob/research/tigerbeetle-vs-postgres/docs/research/tigerbeetle-vs-postgres-ledger.md)). In short:

- Pending entries are closed by post or void entries that name them, once only (`UNIQUE (pending_entry_id)`). A pending entry carries `expires_at` (the PSP's authorization expiry plus a grace period), and a job voids it when it lapses. The PSP, not the ledger, decides expiry: a capture the PSP confirms after the void still posts, and raises a reconciliation break.
- The journal is append-only. Entry ids are idempotency keys derived from the business event (`payment:<id>:capture`, `refund:<refund id>`, `payout:<payout id>`, `settlement:<line id>:<merchant id>`); the same id with a different payload is an error.
- Each account has a balance row with pending and posted totals, updated in the posting's transaction. Postings lock the rows they touch with `SELECT … FOR UPDATE` in account-id order. Pending legs skip the hot accounts' balance rows: authorization, void and expiry update unsettled's pending totals but neither update nor lock PSP clearing's row, whose pending figure is computed from the journal.
- Fee revenue and PSP clearing are single hot rows in Phase 2, on purpose. The fix is chosen from load-test data (section 13).
- Posting logic lives only in the Java ledger module; the database enforces invariants as a backstop. No stored procedures.

### Ledger details this doc settles

A review of ADR 0004 asked the ledger section to settle these or list them as open. These follow from decisions already taken:

- **Sign convention.** Merchant payable accounts (unsettled, maturing, available, risk reserve, payouts in transit) are liabilities and credit-normal: their balance is credits minus debits, and `CHECK (balance >= 0)` applies to that figure. Platform asset and expense accounts are debit-normal.
- **No over-capture.** The payment state machine allows one capture per authorization, at most the authorized amount. The ledger enforces it too: a capture posts no more than its pending entry's amount, to the same accounts. The remainder lapses, as with TigerBeetle's partial post. *Amended by [#72](https://github.com/stvijayanand/plumb/issues/72):* the check takes no lock on the pending entry. A pending entry is never changed, so its amount and accounts can be read without one, and if another entry closes it first, `UNIQUE (pending_entry_id)` stops the capture's insert. (A `FOR UPDATE` lock would also need `UPDATE` privilege on the journal, which the app role doesn't have.)
- **Hardening for Phase 2:**
  - `REVOKE TRUNCATE` as well as `UPDATE` and `DELETE` on journal tables, because row-level triggers don't fire on `TRUNCATE`.
  - The app role doesn't own the journal tables, since an owner can grant itself back what was revoked.
  - The zero-sum trigger also rejects entries with fewer than two lines.
  - A posting takes its hot-row locks as late as possible in the transaction, after the payment state update and the outbox row are prepared, because row locks are held until commit.

Two more were settled with the ledger's first code ([#70](https://github.com/stvijayanand/plumb/issues/70), amending ADR 0004):

- **Balance limits apply to posted balances only.** `CHECK (balance >= 0)` is on the posted balance; pending entries never count against it.
- **Pending legs skip the hot accounts' balance rows.** A pending entry writes its journal lines and updates the merchant's unsettled pending totals, but leaves the PSP clearing balance row alone, so the auth path takes no hot-row lock. The load tests' "before" curve measures this design.

Settled with captures ([#72](https://github.com/stvijayanand/plumb/issues/72)):

- **The caller gives the fees in cents.** A capture carries its platform fee and PSP fee, both on the captured amount, and the ledger records them as given: the PSP fee must match the PSP's own figure for PSP clearing to reconcile, so the ledger doesn't recompute it from a rate.
- **Each capture has a capture record** beside its entry: payment, merchant, capture entry, the capture's business date (from the simulated clock, passed by the caller), its maturity date, its reserve percentage and where its money is now (unsettled at capture). The terms are fixed by privilege as well as by code: the app role may update only the location.
- **Lock order.** A posting writes its entry, lines and capture record first, then takes `SELECT … FOR UPDATE` on every balance row it changes, in account-id order, then updates them.

Settled with expiry ([#73](https://github.com/stvijayanand/plumb/issues/73)):

- **Expiry writes a void per lapsed pending entry**, keyed `payment:<id>:expiry`, for every open pending entry whose `expires_at` is before the instant the caller gives. A run writes all its voids before it locks any balance row, so a run waiting on a racing capture's insert holds no lock that capture needs.
- **Losing the race is a result, not an error.** Whichever closing entry loses on `UNIQUE (pending_entry_id)` (a capture, a void or an expiry) gets "pending entry already closed", with the entry that won. A capture recorded once its pending entry is closed by a void or an expiry posts with no pending entry to close, as "posted as a late capture"; raising the reconciliation break is Phase 5's.

Settled with single-capture settlement ([#74](https://github.com/stvijayanand/plumb/issues/74)):

- **The ledger works the settlement out from the capture.** A settlement line names the payment it settles (its item detail), the PSP, the net the PSP paid and the business date it landed. The ledger takes the amount and both fees from the capture entry and the reserve percentage and maturity date from the capture record, and posts nothing if the line's PSP or net (the captured amount less the PSP fee) differs, or the capture is already settled by another line: posting a guess would hide the break.
- **Holdback rounds half up to the cent.** It is the reserve percentage of the merchant's net, so $960.05 at 10% holds back $96.01.
- **A margin sweep below zero flips,** Dr FBO cash / Cr operating cash, when the PSP fee is more than the platform fee, so the FBO account still holds exactly the merchant's net.
- **Maturity buckets** are a mutable snapshot table beside the balance rows, changed only under the lock on the merchant's maturing balance row. "Arrived" means on or before the settlement date: a capture settling on its maturity date goes straight to available.

Settled with maturation ([#75](https://github.com/stvijayanand/plumb/issues/75)):

- **One entry per merchant per date,** keyed `maturation:<date>:<merchant id>`: Dr maturing / Cr available for every bucket due on that date or earlier. The run reads and empties each merchant's due buckets under the lock on its maturing balance row, and moves their capture records to available.
- **Rerunning a date posts nothing.** Money that reaches a due bucket after the merchant's entry for that date has posted (a settlement processed late) waits for the run of a later date, rather than changing an entry already posted.

Settled with refunds from where the payment's money is ([#76](https://github.com/stvijayanand/plumb/issues/76)):

- **One entry per refund,** keyed `refund:<refund id>`: Dr unsettled, maturing or available, whichever the capture record says holds the payment's money / Cr PSP clearing of the capture's PSP. A refund on a maturing payment takes from that payment's maturity bucket, not the soonest. Both fees stay.
- **A refund locks before it reads where the money is.** It takes the locks on PSP clearing and the merchant's unsettled, maturing and available balance rows in one call, in account-id order, then reads the capture record. Settlement and maturation move a capture record only while they hold those balance-row locks, so the location it reads can't change before it posts. *Widened by #77, below: a reversal now locks every account it may post to.*
- **Until the waterfall ([#77](https://github.com/stvijayanand/plumb/issues/77)),** a refund that account (or bucket) can't cover is rejected and posts nothing. *Superseded by #77, below: such a refund now runs the waterfall.*

Settled with the waterfall and due from merchant ([#77](https://github.com/stvijayanand/plumb/issues/77)):

- **A reversal is one entry, whatever it takes from.** Dr the account (or bucket) where the payment's money is, then available, maturing, unsettled and risk reserve as far as each holds, then due from merchant for the rest / Cr PSP clearing; plus Dr FBO cash / Cr operating cash for the due-from-merchant amount. Each account appears once, so a maturing payment's own bucket and the waterfall's maturing step make one maturing line.
- **The waterfall's maturing step takes the soonest-maturing bucket first,** after the payment's own bucket if that was the first account. The buckets keep summing to maturing.
- **An unsettled payment's first account is its own share of unsettled,** not the whole balance, as a maturing payment's is its own bucket. The waterfall's unsettled step takes other captures' shares, oldest capture first. *Amended with batch settlement (#79), below.*
- **A payer ACH return posts as a refund of the same amount,** keyed `payment:<id>:ach-return` (an ACH debit is returned at most once: see #87, below), kind payer ACH return. Both fees stay, as for a refund; whether fees are kept on a payer ACH return is still open (section 15).
- **A reversal locks everything it may post to before it reads:** PSP clearing, FBO cash, operating cash and the merchant's unsettled, maturing, available, risk reserve and due from merchant, in one call, in account-id order, since how much each holds decides the lines. Taking FBO cash and operating cash later would break the lock order.
- **The FBO identity holds after a top-up once the PSP nets the refund:** for a refund of settled money, FBO cash exceeds the merchant's settled balances by exactly the refund until then, whatever share of it the platform covered.

Settled with batch settlement lines ([#79](https://github.com/stvijayanand/plumb/issues/79)):

- **A batch line's item detail is its captures and the refunds it nets,** each refund one the ledger has already recorded. The ledger posts nothing if a capture isn't the line's PSP's or is already settled, a refund wasn't recorded for that payment and amount, or the line's net isn't the captures' amounts less PSP fees less the refunds. A line with no items at all gets its own error, so reconciliation can tell a missing breakdown from a mismatch. A single-capture line posts as a batch of one. *Amended with payer ACH returns in batch lines (#87), below.*
- **A refund the line nets moved its money when it was recorded,** so the line only nets it in the FBO line. Its merchant entry debits each capture's **share of unsettled**, kept on the capture record: the capture's amount less the platform fee, less what reversals took from it. A refund of an unsettled payment takes only that payment's share; what it can't cover runs the waterfall, whose unsettled step takes other captures' shares, oldest capture first. So a same-batch refund lowers its payment's part and holdback, never below zero, and a refund the waterfall covered isn't charged again against the line's other captures. The shares of a merchant's unsettled captures sum to its unsettled balance.
- **The line locks before it reads the capture records,** since a refund changes a capture's share under the lock on unsettled: PSP clearing, FBO cash, operating cash and each merchant's unsettled, maturing, available and risk reserve, in one call, in account-id order. A duplicate line waits for those locks, then finds the first one's entries.

Settled with due-from-merchant recovery and risk reserve release ([#78](https://github.com/stvijayanand/plumb/issues/78)):

- **A settlement repays due from merchant first.** The merchant's settlement entry credits due from merchant for as much of the captures' shares as the merchant owes, with Dr operating cash / Cr FBO cash for that amount in the same entry, before anything reaches risk reserve, maturing or available. The repayment comes out of the captures closest to payout first (soonest maturity date, then payment id), and each capture's holdback is its reserve percentage of what is left of its share. The line also locks each merchant's due from merchant row, since what it owes decides the lines.
- **Risk reserve is tracked as reserve holds,** one per merchant per release date: the settlement date plus 30 calendar days. Like maturity buckets, they are a mutable snapshot table changed only under the lock on the merchant's risk reserve row, and they sum to its balance. The waterfall's risk reserve step takes from the soonest release date first.
- **Release runs as of a date the caller gives,** one entry per merchant, keyed `reserve-release:<date>:<merchant id>`: Dr risk reserve for every hold due on that date or earlier / Cr due from merchant for as much as is owed (with Dr operating cash / Cr FBO cash) and Cr available for the rest. Rerunning a date posts nothing; reserve that falls due after a merchant's entry for the date posted waits for a later date, as for maturation.
- **Release repays nothing yet in practice:** a reversal empties risk reserve before it creates due from merchant, and a settlement repays due from merchant before it holds anything back, so the two are never both above zero until payout returns exist.

Settled with payer ACH returns in batch lines ([#87](https://github.com/stvijayanand/plumb/issues/87)):

- **A batch line nets payer ACH returns as well as refunds.** Its item detail names each return by its payment and amount; the return must already be recorded, for that payment and amount, through the line's PSP, or the line posts nothing. The line's net is the captures' amounts less PSP fees, less the refunds, less the returns. As for a refund, the return moved its money when it was recorded, so the line only nets it in the FBO line, and a same-batch return lowers its payment's share of unsettled and its holdback exactly as a same-batch refund of the same amount does.
- **A payment has at most one payer ACH return,** for the whole debit. Nacha returns the entry, not part of it, and ACH refunds are likewise full and once only (section 6). So a return needs no id of its own: its entry stays keyed by the payment, `payment:<id>:ach-return`, and a second return of the same payment is a replay (or, for another amount, an entry conflict).
- **A replayed refund or payer ACH return takes no lock.** It looks the entry up before it locks anything, and returns the entry already posted, so a replay holds no lock on the hot FBO cash and operating cash rows. A duplicate that gets past the lookup waits for the locks, then loses on the entry id, so concurrent duplicates still leave one entry.

## 6. Payments

### Payment state machine

Decided in [Payment state machine for card and ACH](https://github.com/stvijayanand/plumb/issues/12), with a [logic prototype](https://github.com/stvijayanand/plumb/blob/prototype/payment-state-machine/orchestrator/PROTOTYPE-payment-state-machine.html) of twelve walkthroughs. Amended since by ADRs 0008, 0010 and 0012 and the failure-mode table.

- **One payment record, two transition tables** (card and ACH), sharing state names where the meaning matches. ACH has no *authorized* state and no pending entry: submit is authorize and capture in one ([ACH research](https://github.com/stvijayanand/plumb/blob/research/ach-returns/docs/research/ach-returns.md)).
- **Commands vs PSP facts.** Commands (from Plumb, the risk service, an analyst or the payer) are **rejected** when illegal and nothing changes. PSP facts can't be rejected, because the money already moved. A fact is **applied** if a transition exists, **ignored** if the attempt has already been through the state it implies (duplicates, out-of-order webhooks), and otherwise raised as a **reconciliation break**: nothing changes and a person investigates.
- **Rejected commands.** An illegal void, cancel, refund or review decision answers 409 `payment_not_voidable`, `payment_not_cancelable`, `payment_not_refundable` or `payment_not_in_review`. A cancel the PSP refuses because the debit has gone too far is `payment_not_cancelable` with the reason `too_late_to_cancel`, and the payment stays in *processing*. A create with a bank account token whose mandate is revoked for that merchant answers 422 `mandate_revoked`.
- **Every PSP call has an unknown-outcome twin**, entered on timeout. It resolves only through a PSP fact, a "no record" answer (back to the in-flight state), or a resend with the **same** PSP idempotency key. A new key is always rejected.
- **Attempts.** A retry is a new attempt on the same payment, up to 3 counted attempts (an uncounted attempt takes the next attempt number but never counts). Each attempt is scored afresh and gets its own PSP keys. Card soft declines are tried again, hard declines fail. ACH R01 gets Nacha's two reinitiations; R02 and unauthorized codes fail, and a revoked mandate blocks another attempt: it is checked before every submit, so an ACH payment whose mandate was revoked after it was created fails with no PSP call. A retryable failure moves the payment to *retry scheduled* (its attempt ends *failed*), out of attempts fails it, and nothing posts either way ([#103](https://github.com/stvijayanand/plumb/issues/103)).
- **Retry delays,** on the simulated clock and configurable: a card soft decline opens the next attempt **1 business day** later, and an R01 is reinitiated **2 business days** after the *debit failed* fact, Plumb's own job opening the attempt with no payer action. An R01 on a debit the merchant was canceling isn't reinitiated. `POST /payments/{id}/cancel` from *retry scheduled* moves the payment to *failed*, for either method. A create whose attempt is soft-declined answers 202 with *retry scheduled*; one that fails answers 402 `payment_failed` with the payment id. If an automatic retry's attempt closes uncounted, no client is there to retry it, so the retry is scheduled again after the same delay. A clock advance stops at each retry's due time, so it runs on time ([#103](https://github.com/stvijayanand/plumb/issues/103)).
- **Uncounted attempts.** An attempt ended `RISK_UNAVAILABLE` (the fallback rejected it) or `PSP_UNAVAILABLE` (both PSP circuits open) made no PSP call. It closes *declined* as uncounted, doesn't count toward the cap, and the payment stays in *created*. The reply is a retryable 503 (`risk_unavailable` or `psp_unavailable`, with the payment id) that isn't saved, and the idempotency lock is released. A retry with the same key takes the key over and opens the next attempt on the same payment, scored afresh. A payment left in *created* this way with no retry for 7 days on the simulated clock is canceled by the sweeper: the payment moves to *canceled*, its attempts stay as they closed, and a later replay of its create key answers 409 `payment_canceled` with the payment id. The sweeper resumes only payments with an open attempt.
- **Refunds are separate records** (requested → succeeded or failed; a succeeded refund can still fail later), allowed from *captured* or *succeeded*. Card refunds may be partial and repeated up to the captured amount; ACH refunds are full and once only. What counts against that is every refund except one that failed before it posted. Anything else is a command the state machine rejects (409 `payment_not_refundable`). A refund's PSP call is keyed `<refund id>:refund` and has its own unknown-outcome state, *refund unknown*, resolved like any other ([#102](https://github.com/stvijayanand/plumb/issues/102)). A refund posts when the PSP confirms it (*refund succeeded*), waterfall and due from merchant included; refunds change the payment's refunded amount, not its state. The ledger posts the amount the PSP's *refund succeeded* fact reports, as it does for a capture. A PSP rejection of a refund, in the request or on a sweeper resend, means the PSP refunded nothing (a resend gets the PSP's first answer back), so the refund fails with no break, unlike a payment's rejected resend (`resend_rejected`). Likewise, a payer ACH return is of the whole debit and happens at most once per payment.
- **Two refund breaks apply the fact and still raise a reconciliation break,** because the money moved in a way the ledger can't undo by itself ([#102](https://github.com/stvijayanand/plumb/issues/102)):
  - **A refund that fails after it succeeded** moves to *failed* and posts nothing: the refund entry recorded on success stands, it still counts against what can be refunded, and a `refund_failed_after_success` break names the refund. A refund that fails before it succeeded posted nothing, so it just fails.
  - **A payer ACH return of a payment already refunded in full** still posts, and raises a `payer_paid_twice` break naming the refund. The PSP can run them the other way round (the return lands while the refund is pending, and the refund then succeeds); the refund still posts, and whichever of the two posts second raises the break, once.
- **Settlement is an amount on the payment, not a state.** Settling more than was captured is a reconciliation break.
- **ACH *succeeded* is not final.** A return moves the payment to *returned* and posts like a refund; an unauthorized code also revokes the mandate. So does an unauthorized code on a *debit failed*. A mandate is the payer's authorization to one merchant, so it is revoked for that merchant and bank account token only.
- **Final states:** declined, failed, voided, expired, canceled, returned. *Captured* and ACH *succeeded* still receive refunds and settlement.

**Card** (step-up runs inside the PSP's authorize, per ADR 0008):

```mermaid
stateDiagram-v2
  [*] --> created
  created --> authorizing: risk approve, review or step up
  created --> declined: risk decline
  authorizing --> awaiting_step_up: PSP needs payer authentication
  awaiting_step_up --> authorized: step-up passed, PSP authorized
  awaiting_step_up --> failed: authentication failed or abandoned (15 min)
  authorizing --> authorization_unknown: call timed out
  authorization_unknown --> authorizing: PSP no record or resend same key
  authorizing --> authorized: PSP authorized
  authorizing --> in_review: PSP authorized, review
  authorization_unknown --> authorized: PSP authorized
  authorizing --> retry_scheduled: soft decline
  authorizing --> failed: hard decline or out of attempts
  retry_scheduled --> created: new attempt
  retry_scheduled --> failed: cancel
  in_review --> authorized: analyst approve
  in_review --> voiding: analyst decline, void or SLA expired
  authorized --> capturing: capture worker, up to authorized, once
  authorized --> voiding: void
  capturing --> capture_unknown: call timed out
  capture_unknown --> capturing: PSP no record or resend same key
  capturing --> captured: PSP captured
  capture_unknown --> captured: PSP captured
  voiding --> void_unknown: call timed out
  void_unknown --> voiding: PSP no record or resend same key
  voiding --> voided: PSP voided
  void_unknown --> voided: PSP voided
  authorized --> expired: PSP expired
  in_review --> expired: PSP expired
  capturing --> expired: PSP expired
```

Not drawn: the PSP can also report expiry from *capture unknown*, *voiding* and *void unknown*, and a decline from *authorization unknown*. An *expired* fact that comes before the *authorized* fact has been applied (in *authorizing*, *awaiting step up* or *authorization unknown*: the authorize's answer and its webhook lost, and the clock past the expiry before the sweeper resolved it) implies the authorization it lapses: the attempt goes through *authorized* (or *in review*) to *expired*, and the ledger records the pending entry, expiring when the PSP let it lapse, for its expiry job to close ([#105](https://github.com/stvijayanand/plumb/issues/105)).

**ACH:**

```mermaid
stateDiagram-v2
  [*] --> created
  created --> submitting: risk approve
  created --> in_review: risk review or step up
  created --> declined: risk decline
  in_review --> submitting: analyst approve
  in_review --> canceled: analyst decline or SLA expired
  submitting --> submit_unknown: call timed out
  submit_unknown --> submitting: PSP no record or resend same key
  submitting --> processing: PSP accepted
  submit_unknown --> processing: PSP accepted
  processing --> succeeded: PSP succeeded
  processing --> canceling: cancel
  canceling --> canceled: PSP canceled
  canceling --> processing: too late to cancel
  canceling --> cancel_unknown: call timed out
  cancel_unknown --> canceling: PSP no record or resend same key
  cancel_unknown --> canceled: PSP canceled
  canceling --> succeeded: PSP succeeded
  processing --> retry_scheduled: R01, reinitiations left
  processing --> failed: R02, unauthorized or out of attempts
  retry_scheduled --> created: reinitiate, new attempt
  retry_scheduled --> failed: cancel
  succeeded --> returned: return (e.g. R29)
```

Not drawn: *debit failed* can arrive in *submitting*, *submit unknown*, *canceling* and *cancel unknown*, and *succeeded* in *submit unknown* and *cancel unknown*; *cancel unknown* also goes back to *processing* when a resend finds it too late to cancel.

### Payer and payment-method details

`POST /payments` takes two optional objects, which the billing client already has from tokenizing at the PSP. Every field in them is optional, and a rule whose inputs are missing isn't evaluated.

| Field | Type | Meaning |
| --- | --- | --- |
| `payer.reference` | string, ≤ 128 | the merchant's own id for the payer (**payer reference**, see the glossary) |
| `payer.country` | ISO 3166-1 alpha-2 | as the billing client knows it |
| `payer.ip` | IPv4 or IPv6 | logged in the snapshot; no rule reads it at launch |
| `payment_method.fingerprint` | string, ≤ 128 | the PSP's stable id for the card or account (**payment-method fingerprint**) |
| `payment_method.country` | ISO 3166-1 alpha-2 | the card's issuing country; ignored for ACH (not sent to risk) |

A wrong type, an unknown field, an unassigned country, a malformed IP or a string over 128 characters is a 400 before anything is saved. Both objects are stored on the payment as sent, shown as sent by `GET /payments/{id}`, part of the idempotency request hash, carried by `payment.updated` v3 (absent when not sent), and sent to the risk service in `RiskRequest` in the shape of `schemas/risk/decision.request.v1.schema.json`.

### Idempotency

Three layers, each making one thing happen once ([ADR 0007](adr/0007-api-idempotency-keys.md)):

| Layer | Key | Happens once per |
| --- | --- | --- |
| API | `Idempotency-Key` header, unique per merchant | client intent |
| PSP | `<attempt id>:<operation>`, or `<refund id>:refund` | PSP call |
| Ledger | entry id derived from the business event ([ADR 0004](adr/0004-postgres-ledger-journal.md)) | ledger event |

Keys are required on every mutating endpoint and stored in Postgres in the payment's transaction. A different body under the same key is 422; a duplicate in flight is 409 at once, never blocked; a replay returns the original saved response, so a client retry never calls the PSP. Records last 7 days, backed by a permanent unique key on payments. A crashed request resumes from the payment's state with the same PSP key, and a sweeper resolves payments stuck longer than the 30 s lock without waiting for the client.

### PSP interface

One `PspGateway` interface shaped by the state machine, not by any vendor; sealed results including `Unknown` and `NoRecord`; webhooks normalised into an inbox of PSP facts with `UNIQUE(psp, psp_event_id)`. Two simulator instances come first, with per-attempt pinning and circuit-breaker failover. The router picks the attempt's PSP after the risk check, in T2, from the method's PSPs in configured order (primary first), only among PSPs that declare the method; an ACH payment held for review is routed when an analyst approves it, right before its submit; an attempt that ends at risk, or an ACH review declined, has no PSP ([#136](https://github.com/stvijayanand/plumb/issues/136)). Each PSP has a circuit breaker that counts consecutive `Unknown` results (timeouts, resets, 5xx) across every call on it, pinned calls and the sweeper's queries included, and any other answer closes; only the router consults it, skipping a PSP whose circuit is open ([#137](https://github.com/stvijayanand/plumb/issues/137)). With every eligible circuit open the attempt ends `PSP_UNAVAILABLE` in T2, before any PSP call, as failure-mode rule 5 says; an analyst's approval of an ACH payment in review is then not applied, and answers a retryable 503 `psp_unavailable` that saves nothing, the payment staying *in review* ([#138](https://github.com/stvijayanand/plumb/issues/138)). A Stripe test-mode adapter must pass the same contract suite in phase 5 ([ADR 0008](adr/0008-one-psp-interface-simulator-first.md); [Stripe research](https://github.com/stvijayanand/plumb/blob/research/stripe-test-mode/docs/research/stripe-test-mode-psp-shape.md)). Settlement and PSP fees sit outside the interface: each PSP writes a normalised daily settlement file, and a reported fee that differs from the configured schedule is a break.

## 7. Payer risk decisioning

- **Synchronous, before any PSP call, on both card and ACH** ([ADR 0010](adr/0010-synchronous-risk-check.md)). Budget: risk decision p99 under 50 ms on the risk service's own span. Deadline: the orchestrator waits 100 ms and doesn't retry. One risk outcome per attempt, committed before the PSP call and never changed; a late decision is logged but not applied. Review is the only post-authorization hold. Shadow candidates score after the live reply.
- **Rules only at launch; the model joins after shadow mode** ([ADR 0011](adr/0011-rules-first-most-restrictive-wins.md)). Rules and score each propose a decision and the most restrictive wins: decline > review > step up > approve. Each rule has one fixed action; the score proposes through three thresholds chosen by the cost curve. Rules and their config ship together as one versioned rule set. Every fired rule logs a reason code; the API returns only a generic `risk_declined`. Replay re-runs the logged rule set and model on the logged feature snapshot. In shadow mode a separate scorer, behind the `risk.decisions` topic, decides each live decision's snapshot again with the challenger, and the two are compared on labels at least 60 days old ([the Phase 4 report](shadow-vs-live-phase4.md)). The challenger becomes the champion only when a person switches it. If the model fails, the risk service decides on rules alone (`MODEL_UNAVAILABLE`): that is not a fallback.

  | Launch rule | Action |
  | --- | --- |
  | Velocity, extreme (card testing) | decline |
  | Velocity, elevated | step up |
  | New payment method + large amount | step up |
  | Mismatched geography | step up |
  | Amount anomaly | review |

- **The fallback depends on the payment's group, not on each rule** ([ADR 0012](adr/0012-risk-fallback-by-payment-group.md)). When the risk service gives no decision (timeout, error, unreadable reply, open circuit, Redis down), the orchestrator applies one versioned fallback policy: card → step up (a card that can't authenticate is rejected); ACH → approve up to $5,000, rejected above it. A rejection is decline `RISK_UNAVAILABLE`, returned as retryable `risk_unavailable` and not counted toward the cap. Fallback outcomes are flagged and never re-scored.

**Known limits, accepted:** rule declines produce no labels, so later models learn only from what the rules let through, and the model card says so. The review cap (about 2%) is a target that shapes thresholds and alerts, never a runtime limit.

## 8. Payouts and the merchant risk policy

### Schedule

Cadence, delay after capture and risk reserve are configuration by merchant tier, read on a simulated clock shared with the PSP simulator ([ADR 0013](adr/0013-tiered-payout-schedule-on-simulated-clock.md)). The Java core owns that clock and pushes each advance to the other processes ([ADR 0015](adr/0015-core-owns-the-simulated-clock.md)):

| Setting | Established | New (first 30 days, until graduation) |
| --- | --- | --- |
| Cadence | daily | weekly |
| Delay after capture | T+2 business days | T+7 business days |
| Risk reserve | 0% | 10% of each capture's net, released 30 days later |

Business days are weekdays with no holidays; windows count calendar days. An available balance under $10 is carried forward. The per-merchant override may only set a reserve floor; tier and holds change only through policy decisions.

**The delay is enforced by the maturing account** ([ADR 0014](adr/0014-maturing-sub-account-enforces-payout-delay.md)). Each capture gets a maturity date when it posts (fixed, never recomputed); settlement credits maturing; a daily maturation run, before the payout run, moves everything due to available. A missed run delays payouts but never overpays.

### Payout state machine

Decided in [Payout state machine and bank rail simulator](https://github.com/stvijayanand/plumb/issues/32), with a [logic prototype](https://github.com/stvijayanand/plumb/blob/prototype/payout-state-machine/payouts/PROTOTYPE-payout-state-machine.html) of eleven walkthroughs.

```mermaid
stateDiagram-v2
  [*] --> scheduled
  scheduled --> initiated: payout run (under available-row lock)
  scheduled --> skipped: hold, blocked account or under $10
  initiated --> sending: send (key = payout id)
  initiated --> canceled: hold placed or operator cancel
  sending --> send_unknown: call timed out
  send_unknown --> sending: resend, same key
  send_unknown --> initiated: bank has no record
  sending --> sent: bank accepted
  send_unknown --> sent: bank accepted
  sending --> failed: bank rejected at submit
  send_unknown --> failed: bank rejected at submit
  sent --> paid: bank paid
  sent --> returned: bank returned (before paid)
  paid --> returned: bank returned (after paid)
```

- **Same rules as payments.** Commands are rejected when illegal; bank facts are applied, ignored or raised as reconciliation breaks.
- **Every run records a payout**, one per merchant per run date. A hold, a blocked bank account or under $10 ends it as *skipped* with its reason, posting nothing.
- **The amount is fixed at initiation**, in one transaction under `FOR UPDATE` on the merchant's available row: read the hold and account status, then post the whole available balance to payouts in transit.
- **Hold vs initiation: both take the lock.** Placing a hold cancels every unsent initiated payout in the same transaction; the sender claims a payout with a conditional update from *initiated*, so exactly one side wins. A hold can't recall a payout already sending, sent or paid.
- **Send unknown** resolves only through a bank fact or a same-key resend. "No record" goes back to *initiated*, so a hold placed meanwhile can still cancel it.
- **Any return or rejection blocks the bank account** until an operator re-confirms it. A returned payout is never resent; the next payout is a new record. Returned money credits available, repaying due from merchant first.
- **Bank rail simulator:** deterministic, one behaviour per seeded bank account (healthy; slow bank; closed account R02 after paid; no such account R03 before paid; invalid account R04 at submit; send times out and the bank got it; send times out and the bank never got it); paid the next business day; returns within 2 business days. Chaos picks a behaviour per payout from a seed. It also writes the daily FBO balance file.

### Merchant risk policy

Merchant risk is a deterministic rules policy, not a model: it acts on money the platform already holds, asynchronously, outside the auth path, and never approves or declines a payer's payment ([ADR 0002](adr/0002-merchant-risk-rules-policy.md)). Thresholds decided in [Merchant risk policy thresholds and tier moves](https://github.com/stvijayanand/plumb/issues/34):

- **Inputs.** Account age; refund rate; card chargeback rate; payer ACH unauthorized and overall return rates; events: shortfall covered, debt written off, payout return. Rates by count over a rolling 30 calendar days; a rate rule fires only with at least 20 transactions in the window.
- **Runs** daily before the payout run, and at once on an event. A policy decision is recorded only when something changes, with reason codes and the threshold-table version, so it can be replayed.
- **Two axes.** Tier only graduates, new → established, at the first daily run on or after day 30 with normal escalation, at least 20 transactions, refund rate under 5%, and no chargebacks, unauthorized ACH returns or covered shortfall ever. Tightening is a separate **escalation level**:

  | Input | → Elevated (25% reserve) | → Held (payout hold) |
  | --- | --- | --- |
  | Refund rate | ≥ 10% | ≥ 20% |
  | Chargeback rate (card) | ≥ 0.75% | ≥ 1.5% |
  | Payer ACH unauthorized return rate | ≥ 0.5% | ≥ 1.0% |
  | Payer ACH overall return rate | ≥ 7.5% | ≥ 15% |
  | Events | shortfall covered; payout return | debt written off |

- **Step-down.** Held → elevated after 14 clean daily runs with no open due-from-merchant balance; elevated → normal after 30. A write-off hold never steps down automatically.
- **Operators** may move escalation one level as a recorded policy decision. An operator hold release suspends the rate rules for 14 days and is the only way to lift a write-off hold.
- **Reserve.** The percentage is fixed per capture; the effective reserve is the higher of the policy's and the override floor.

**Bust-out exposure is bounded, not detected.** A new merchant that ramps up and disappears inside its first weeks is covered only by what the T+7 delay and the 10% reserve still hold. A merchant model is a stretch goal and would feed the same policy as one more input.

## 9. Events

Events reach Kafka only through a transactional outbox written in the same transaction as the change that caused them, relayed by a polling worker under an advisory lock, delivered at least once ([ADR 0009](adr/0009-transactional-outbox-to-kafka.md)). A Kafka outage never touches the auth path.

| Topic | Carries | Key |
| --- | --- | --- |
| `payments` | payment, attempt and refund events, including risk outcomes and fallbacks | payment id |
| `ledger.entries` | every pending, posted and void entry, with its lines | merchant id (`platform` for platform-only entries) |
| `payouts` | payout lifecycle events | merchant id |
| `risk.decisions` | live and shadow decisions | payment id |

Order holds per key only. Events are fat JSON with schemas in the repo and deterministic event ids. Consumers dedupe through an inbox and declare what happens on a persistent failure: **halt** for anything acting on money or payment state (reconciliation, the review queue), **park** to a dead-letter table with redrive for aggregating consumers (features, labels, analytics). Kafka keeps 30 days and is a transport; Postgres is the record. Consumers that act on a payment follow the risk outcome in `payments`, not `risk.decisions`. The risk service writes its `risk.decisions` outbox rows from Phase 3, so no decision is missing from the stream; since Phase 4 a relay of its own publishes them to Kafka, that backlog first ([#171](https://github.com/stvijayanand/plumb/issues/171)). Shadow mode is to be the first consumer.

## 10. Auth-path latency budget

Decided in [Auth-path latency budget](https://github.com/stvijayanand/plumb/issues/19). No ADR: the shares are tunable proposals.

**Measurement.** Payment API latency is the orchestrator's HTTP server span minus its `PspGateway` client spans. The risk *share* is measured on the orchestrator's risk client span; the 50 ms risk *budget* on the risk service's server span. Both are reported.

**Shares are diagnostic, not gates.** p99s don't add, so the shares sum to 250 ms as a guide to where to look. Only the end-to-end p99 (the Phase 3 gate) and the risk server p99 are targets. A step over its share is recorded as a span attribute and alerts.

| Step | Span | Share (p99) |
| --- | --- | --- |
| Ingress: auth, validation, serialisation | server span minus children | 15 ms |
| T1: claim key + insert payment | db span | 15 ms |
| Risk call | risk client span | 100 ms (= deadline) |
| T2: commit risk outcome | db span | 15 ms |
| T3: PSP result + pending entry + outbox + response | db span | 40 ms |
| Headroom: GC, scheduling on 4 shared vCPUs | — | 65 ms |

The risk share is the whole deadline so the timeout-then-fallback path still fits. T3 holds the lock on PSP clearing, the hot account, so the hot-account fix is judged on T3's span before and after.

**Observe, never abort.** The 100 ms risk deadline is the only latency cutoff that changes behaviour; there is no request-wide deadline. Postgres safety timeouts (`lock_timeout` 2 s, `statement_timeout` 5 s, 1 s pool wait) catch stalls: before the PSP call they fail the request with a retryable 503; in T3 they are retried in the request and then left to the sweeper. T3 never gives up for being slow, since that would leave an authorization the ledger doesn't know about. The 10 s PSP client timeout and the 30 s idempotency lock are unchanged.

The 250 ms target covers every mutating endpoint. Refund, void, cancel and analyst decisions have no risk call. The background capture worker isn't a request; it gets a lag and throughput metric.

## 11. Failure modes

Decided in [Auth-path failure-mode table](https://github.com/stvijayanand/plumb/issues/22). Rules that cut across the table:

1. **One apply-PSP-fact function** serves the request's T3, the webhook worker and the sweeper: lock the payment row, apply or ignore the fact, write the pending entry (written once, by its event-derived id) and the outbox row. T3 applies the fact if it isn't already applied, then saves a response built from current state, so a webhook that wins the race is harmless.
2. **A retryable 503 releases the idempotency lock** (best effort; the 30 s expiry is the backstop), so a replay takes over at once.
3. **A PSP timeout in the request** commits *authorization unknown* / *submit unknown* and replies **202** with that status. No in-request status query.
4. **`NotExecutedRetry`** is honoured with the same key within the 10 s PSP timeout; past that, the payment stays in flight, the client gets 202 *processing*, and the sweeper resends.
5. **Both PSP circuits open:** the attempt ends with `PSP_UNAVAILABLE` before any PSP call; retryable `psp_unavailable`, not counted.
6. **Redis down** is a risk-service error, so the fallback applies. The risk service never decides on rules without velocity features.
7. **Abandoned step-up** is ended by the PSP after 15 simulated minutes; the payment fails and the attempt counts.
8. **Webhook intake** acks 2xx only after the inbox commit.
9. **The sweeper resumes every stuck payment**, *created* included, re-asking the risk service with the same attempt id where no outcome is committed. A payment is stuck once it has waited on Plumb (an open attempt in *created*, a PSP call in flight, an unknown outcome) longer than the 30 s lock, on the wall clock; one it can't resolve waits another 30 s. For an unknown outcome it queries the PSP: `NoRecord` moves it back to the in-flight state and sends the call with the same key; a record means the call ran, so it first applies the facts the query answers (rule 10), and if the payment still waits on the call, resends with the same key and applies the fact in the PSP's replayed answer, which carries the original event id and `occurred_at`. So a webhook-only fact lost while the outcome is unknown (an expiry during *void unknown*, say) is applied, not met by a resend the PSP rejects. A call in flight is resent with the same key. No path ever uses a new PSP key. A resend the PSP rejects (a cancel refused because the debit failed, a capture of an expired authorization) would get the same stored answer forever, so the sweeper first queries the PSP and applies the facts it answers: a fact whose webhook was lost (the debit's failure) may explain the rejection and move the payment on. Still where it was, it raises one reconciliation break (`resend_rejected`, naming the PSP's answer) and the sweeper stops taking the payment up until a PSP fact moves it to another state; a decline stops it the same way without a break, for automatic retries to handle.
10. **The sweeper also queries for facts that come only by webhook** (rows 30 and 32, [#119](https://github.com/stvijayanand/plumb/issues/119)): an ACH debit's success, failure or return, an authorization's expiry, the PSP giving up on step-up, a step-up's *authorized*, an ACH refund's success or later failure. A payment or refund that has waited on one longer than its threshold, on the simulated clock, is queried at the PSP: a card *awaiting step up* after 30 minutes (the PSP gives up after 15), a card *authorized* or *in review* an hour past its PSP's authorization expiry, an ACH debit *processing* or *succeeded* and an ACH refund *requested* (once the PSP accepted it) or *succeeded* after 3 business days, all configurable. A card's wait counts from the PSP's authorization and an ACH debit's from the PSP's acceptance, so a card approved out of review, or a debit left *processing* by a cancel too late, doesn't restart it; an ACH debit's or refund's *succeeded* wait counts from the PSP's success, and so does the return window ([#134](https://github.com/stvijayanand/plumb/issues/134)), so a success learned of late, its webhook lost, doesn't push them back. Its first query may then be due already, and runs at the next clock step or sweep; if the return window has closed too, no query is due. The status query answers every fact the PSP has given about the payment or refund so far, with their own event ids and `occurred_at`, and each goes through the apply-PSP-fact function as a webhook's would, so one already applied is ignored, and a webhook that comes late or twice changes nothing more. Still waiting after the query, it is asked again each day, at the day boundary, where a clock advance stops anyway; one *succeeded* is asked each day until the return window closes (60 days, Nacha's longest, for an unauthorized debit), and a return or refund failure after that relies on its webhook. A clock step waits 5 s by default for the facts the PSP reports emitting: a dropped one is recovered this way. The query runs as a due job at each clock step, which stops at the threshold, and in each sweep for a query that got no answer.

Steps of create payment: **T1** claim key + insert payment *created* → **risk call** → **T2** commit risk outcome + state → **PSP authorize/submit** → **T3** apply PSP result → reply.

| # | Step | Failure | Client sees | State left behind | Who recovers, how | Proof |
| --- | --- | --- | --- | --- | --- | --- |
| 1 | T1 | Concurrent duplicate, same key | 409 `request_in_progress`, `Retry-After: 1` | First request carries on | Client retries, gets the saved response | Property test: N parallel requests, one key, one payment, one PSP call |
| 2 | T1 | Same key, different body or endpoint | 422 `idempotency_key_reused` | Nothing | Client uses a new key | Unit test |
| 3 | T1 | Replay after completion | Saved original response | Unchanged | — | Integration test |
| 4 | T1 | Create replay after 7-day purge | 409 `idempotency_key_expired` + payment id | Unchanged | — | Integration test |
| 5 | T1 | Postgres stall (lock/statement/pool timeout) or down | 503 retryable, lock released | None, or *created* | Client retry resumes | Testcontainers: pause Postgres |
| 6 | T1 | Orchestrator crash before commit | Connection drops | Nothing | Client retry starts fresh | Testcontainers: kill orchestrator |
| 7 | Risk | No answer in 100 ms, connection error, 5xx, unreadable | Card: step-up flow; ACH ≤ $5,000: proceeds; ACH > cap: retryable `risk_unavailable` | Fallback committed in T2 (`RISK_TIMEOUT` / `RISK_ERROR`, policy version) | Nothing to recover; a late decision is logged, never applied; rejected attempt not counted | Risk latency injection; **game day: risk service goes dark at peak** |
| 8 | Risk | Circuit breaker open | As row 7, without the 100 ms wait | Fallback with `RISK_CIRCUIT_OPEN` | Half-open probes close it | Same game day |
| 9 | Risk | Redis or decision-log DB down | As row 7 | Fallback (`RISK_ERROR`) | Fallback-rate alert | Testcontainers: stop Redis |
| 10 | Risk | Risk service logs the decision, crashes before replying | As row 7 | Fallback committed; decision stays in the log, not applied | — | Kill risk service mid-call |
| 11 | Risk | Orchestrator crashes during the risk call | Connection drops | *created*, record in progress, no outcome | Replay after the lock expires, or the sweeper, re-asks risk with the same attempt id | Kill orchestrator during risk call |
| 12 | Risk | Duplicate call, same attempt id | — | — | Risk service returns its logged decision | Risk service test |
| 13 | T2 | Postgres stall | 503 retryable, lock released | *created*, no outcome | Replay re-asks risk; a different answer is fine, nothing was acted on | Pause Postgres after risk reply |
| 14 | T2→PSP | Crash after T2, before the PSP call | Connection drops | *authorizing* / *submitting* | Replay or sweeper queries the PSP: `NoRecord`, then call with the same key | Kill orchestrator before PSP call |
| 15 | PSP | Timeout, reset, 5xx, 5xx with side effect (`Unknown`) | 202 *authorization unknown* / *submit unknown* (saved, replayed) | `*_unknown` committed in T3 | Webhook, or sweeper after 30 s: query, then fact or `NoRecord` and resend same key | Simulator "timeout after authorize"; chaos 5xx with side effect |
| 16 | PSP | `NotExecutedRetry` | 202 *processing* if not done within 10 s | *authorizing* / *submitting* | Request retries same key; then sweeper resends | Simulator rate-limit scenario |
| 17 | PSP | One PSP's circuit open | Normal | New attempts routed to the other PSP; in-flight calls stay pinned | Breaker half-open probes | Chaos: PSP A all timeouts |
| 18 | PSP | Both circuits open | Retryable `psp_unavailable` | Attempt ended `PSP_UNAVAILABLE`, not counted | Client or autopay tries again | Chaos: both PSPs down |
| 19 | PSP | Resend of a call already executed | Original result | No second authorization | PSP replays on `<attempt id>:<operation>` | Contract suite |
| 20 | T3 | Crash after PSP returned, before T3 | Connection drops | *authorizing*; PSP has authorized | Webhook applies the fact via the shared function, or replay/sweeper resends same key and the PSP replays | Kill orchestrator after PSP response |
| 21 | T3 | Webhook arrives before T3 commits | Normal response | Applied once | Row lock serialises; T3 ignores the applied fact, still saves response | Simulator instant-webhook scenario |
| 22 | T3 | Postgres stall after in-request retries | 503 retryable, lock released | *authorizing*, PSP authorized | Replay or sweeper resends same key, applies once | Pause Postgres after PSP call |
| 23 | Reply | Crash after T3, before reply | Connection drops | Complete | Client replay gets the saved response | Kill orchestrator after commit |
| 24 | Capture worker | Worker crash or down | — | *authorized* | Worker restarts and picks up uncaptured authorized payments (`SKIP LOCKED`) | Kill worker |
| 25 | Capture worker | Capture timeout | — | *capture unknown* | Webhook or sweeper; captured fact posts once | **Game day: PSP times out after capturing** |
| 26 | Capture worker | Two workers take the same payment | — | One capture | Row lock + key `<attempt id>:capture` | Concurrency test |
| 27 | Capture worker | Down past authorization expiry | — | *expired*, pending entry closed | PSP expiry fact; worker-lag alert | Simulated clock jump |
| 28 | Webhooks | Duplicate or out of order | — | Unchanged | Inbox unique key; state machine ignores | Chaos: duplicate/out-of-order webhooks |
| 29 | Webhooks | Receiver crash before inbox commit | — | Not recorded | No 2xx, PSP redelivers | Kill receiver |
| 30 | Webhooks | Webhook lost | — | Unresolved | Sweeper status query | Chaos: drop webhooks |
| 31 | Webhooks | Contradictory fact | — | Unchanged | Reconciliation break, a person investigates | Simulator contradiction scenario |
| 32 | Step-up | Payer never completes | Payment *failed* (via `GET`/event) | *failed*, attempt counted | PSP sends *authentication failed* after 15 simulated min; sweeper backstop | Simulated clock jump |
| 33 | Outbox | Kafka down | Normal | Rows accumulate in Postgres | Relay catches up; lag alert > 60 s | Stop Kafka under load (`OutboxRelayFailureTest.whileKafkaIsDownEventsCommitAndOnceItIsBackEveryOneArrivesInEachKeysVersionOrder`) |
| 34 | Outbox | Relay crash between send and mark | — | Event sent twice | Consumer inbox dedupes on `event_id` | Kill relay mid-batch (`OutboxRelayFailureTest.aRelayStoppedAfterSendingAndBeforeMarkingIsFollowedByOneThatSendsTheSameEventIdsAgain`) |
| 35 | Outbox | Active relay dies | — | — | Standby takes the advisory lock | Kill active relay (`OutboxRelayLockTest`) |
| 36 | Outbox | Consumer fails persistently | — | Halted partition or parked event | Halt + alert (money, payment state) or park + redrive (analytics) | Poison-event drill |
| 37 | Other PSP calls | Refund, void, cancel, analyst decisions: timeout, crash, duplicate | Same as rows 1–6, 15, 19–23 | Same `*_unknown` states (refund: own record) | Same: shared fact function, sweeper, same-key resend | Contract suite + simulator scenarios |

**The two game days** are rows 7–8 (stop the risk service at peak; no manual switch, so the circuit breaker is exercised too) and row 25 (the PSP times out after capturing). Each produces a report: what broke, what held, what changed.

Payout-side failures (send unknown, bank rejection, returns, hold races) are handled by the payout state machine in section 8 and its prototype walkthroughs, not by this table.

## 12. Alternatives considered

Each fork has its own ADR with the options and why they lost. The headline trade-offs:

| Fork | Chosen | Main alternative | Why | ADR |
| --- | --- | --- | --- | --- |
| Where eligibility lives | Real sub-accounts of merchant payable | Settled flag, or balance views | One locked balance read; a journal entry per change in eligibility | [0001](adr/0001-unsettled-and-available-ledger-sub-accounts.md) |
| Merchant risk | Deterministic rules policy | Bust-out model | No labelled data, too few events, actions must be explainable | [0002](adr/0002-merchant-risk-rules-policy.md) |
| Deployment | One Compose stack, one on-demand instance for demos | EKS/ECS, MSK, RDS | Idle cost under $1 a month; orchestration isn't the signal | [0003](adr/0003-single-instance-demo-deployment.md) |
| Ledger store | Postgres journal on TigerBeetle's model | TigerBeetle | Posting, state and outbox in one transaction; no second datastore | [0004](adr/0004-postgres-ledger-journal.md) |
| Who holds merchant money | Platform, in FBO, as agent of payee | Stripe Connect | Only holding the money needs the ledger, settlement and payouts | [0005](adr/0005-fbo-funds-as-agent-of-payee.md) |
| Merchant shortfalls | Due from merchant, platform covers, recovered from credits | Let available go negative | All merchant accounts non-negative; exposure is one balance | [0006](adr/0006-negative-balance-policy.md) |
| API idempotency | Postgres keys, 409 on conflict, replay original | Redis; block duplicates | Atomic with the payment; deterministic replay | [0007](adr/0007-api-idempotency-keys.md) |
| PSP abstraction | One state-machine-shaped interface, two simulators first | Stripe first, Stripe-shaped | Only a simulator produces failures on demand; two make failover real | [0008](adr/0008-one-psp-interface-simulator-first.md) |
| Event publishing | Transactional outbox, polling relay | Direct publishing; Debezium | No dual write; Debezium is the named switch | [0009](adr/0009-transactional-outbox-to-kafka.md) |
| Risk placement | Synchronous before any PSP call | Async with post-auth hold | Step-up and card-testing defence need the decision first; ACH can't be held | [0010](adr/0010-synchronous-risk-check.md) |
| Launch scoring | Rules first; most restrictive wins | Rules plus model from day one | No evidence the score fits Plumb's traffic; model can only tighten | [0011](adr/0011-rules-first-most-restrictive-wins.md) |
| Risk service down | Fallback by payment group | Fail-open/closed per rule | No rule runs when the service is down | [0012](adr/0012-risk-fallback-by-payment-group.md) |
| Payout timing | Tiered configuration on a simulated clock | Hard-coded; one global schedule; real time | Changes without deploys; demos and tests advance days | [0013](adr/0013-tiered-payout-schedule-on-simulated-clock.md) |
| Simulated clock across processes | The Java core owns it in Postgres and pushes advances; frozen between advances; business time only | A clock service; a script with no owner; time ticking from an offset | No new service, survives restarts, drills replay exactly | [0015](adr/0015-core-owns-the-simulated-clock.md) |
| Delay enforcement | Maturing sub-account | Delay the settlement posting; compute at payout | Keeps the FBO identity and a one-row eligibility read | [0014](adr/0014-maturing-sub-account-enforces-payout-delay.md) |

## 13. Deployment, cost and load testing

### Deployment and cost

One Docker Compose stack runs everything: on the laptop for development and screen-share interviews, and on one on-demand t4g.xlarge (4 vCPU, 16 GB, ARM) in us-west-2 behind a Cloudflare Tunnel, only for scheduled demos and load tests ([ADR 0003](adr/0003-single-instance-demo-deployment.md)). Managed services that bill by the hour (EKS, MSK, RDS, ElastiCache, NAT gateway, ALB, CloudWatch) are replaced by containers or avoided.

| Tier | What | When up | Cost |
| --- | --- | --- | --- |
| Always on | Public repo, docs site on GitHub Pages, demo video, dashboard screenshots | always | $0 |
| Local | Full stack in Docker Compose | while developing, screen-share interviews | $0 |
| Cloud demo | Same stack on one EC2 instance behind the tunnel | scheduled demo or load test only | about $0.14/hour |

`make demo-up` creates the instance with Terraform (no inbound rules), boots Compose and the tunnel, seeds deterministic synthetic data and the registered model, starts a traffic generator, and prints the URLs; target under 10 minutes. `make demo-down` destroys everything and fails loudly if anything tagged `project=plumb` is left. Guardrails: 3-hour self-terminate, nightly `demo-down`, budget alerts at $10 and $25, a separate AWS account locked to us-west-2, and a deny list (EKS, MSK, RDS, NAT gateway, load balancer, Elastic IP) whose exceptions each need an ADR. Expected cost: under $1 idle, about $1.50 typical (10 demo hours), about $7.50 heavy (40 hours with load tests).

### Load-test methodology

Load tests on one shared 4 vCPU box describe that box, not the architecture, so the report frames its numbers as **relative measurements in a stated reference environment**. Co-location, GC overlap, burstable CPU credits and EBS fsync inflate p99; localhost calls and unreplicated Kafka and Postgres deflate it. Rules for the report:

1. State the environment precisely: instance type, credit mode, everything co-located, single broker, no replication, versions.
2. Run k6 off-box on a c7g.large in the same availability zone, with arrival-rate executors so slow responses don't hide the tail.
3. Measure the risk budget server-side, from the risk service's span, separately from end-to-end latency.
4. Publish a throughput-vs-p99 curve, marking where latency bends and what saturated first.
5. Lean on same-box comparisons (risk in the path vs bypassed; hot-account fix on vs off).
6. Report p50, p95, p99 and p99.9, sample counts, a warm-up, at least three runs.

**The bottleneck to hunt is hot accounts.** Every payment posts to fee revenue and PSP clearing, which become lock-contention points before CPU runs out (T3's span). Finding it, fixing it (sharded accounts or batched postings) and showing the before-and-after curve is the deliverable, more than any absolute p99. An optional one-off run on a non-burstable instance can give a production-like number, priced first.

## 14. Metrics, SLOs and build plan

Starting targets, to tune once load-test data exists. Latency targets apply to the reference environment.

| Area | Metric | Starting target |
| --- | --- | --- |
| Correctness | Ledger entries that don't sum to zero | 0, enforced |
| Correctness | Duplicate charges under concurrent retries | 0 |
| Latency | Risk decision, p99 (risk server span) | under 50 ms |
| Latency | Payment API, p99, excluding PSP time | under 250 ms |
| Availability | Auth-path success with the risk service down | card at the step-up pass rate; ACH up to the $5,000 cap, retryably rejected above ([ADR 0012](adr/0012-risk-fallback-by-payment-group.md)) |
| Reconciliation | Unexplained breaks after the daily run | 0 open past 24 hours |
| Risk | Fraud caught, by count and by dollars | report both |
| Risk | False-positive rate and approval rate | report both |
| Risk | Share of transactions sent to review | target about 2%, alert above |

The headline risk result is a **cost curve**, not an accuracy score: expected cost at each score threshold, with the chosen thresholds marked.

$$\text{Cost}(t) = \sum_{\text{missed fraud}} (\text{amount} + \text{chargeback fee}) + \sum_{\text{false declines}} \text{lost margin} + N_{\text{review}}(t) \times c_{\text{review}}$$

A step-up adds two terms: the fraud it fails to stop, costed as missed fraud, and the genuine payers it loses, costed as lost margin. The parameters, the chart and the chosen thresholds are in [cost-curve.md](cost-curve.md).

The **go-live test** for a challenger: it costs less than the champion on mature labels, reviews at most 2% of payments and scores at a p99 under 20 ms. Passing makes promotion possible, not automatic. [The Phase 4 shadow report](shadow-vs-live-phase4.md) applies it, and the [model card](model-card.md) describes the model.

### Build plan

26 weeks at roughly 10–12 hours a week. A phase starts only when the previous gate is met.

| Phase | Weeks | Build | Gate |
| --- | --- | --- | --- |
| 1 Foundations | 1–2 | This doc, domain model, chart of accounts; monorepo, CI, Compose stack; PSP simulator skeleton | This doc reviewed by a peer or mentor |
| 2 Ledger + core | 3–8 | Ledger with database invariants; payment API, state machine, idempotency; outbox to Kafka; PSP routing and failover | Zero double posts under concurrent duplicate retries; property tests green |
| 3 Risk decisions v1 | 9–13 | Risk API in the auth path; rules, Redis online features; decision log with reason codes, replay | p99 within budget under load; any decision replayable; fallback ADR written ([ADR 0012](adr/0012-risk-fallback-by-payment-group.md), done) |
| 4 Model + review | 14–19 | Model on public data, MLflow; shadow mode, champion vs challenger; review queue, holds, labels | Cost curve and thresholds published; shadow-vs-live report written |
| 5 Harden + publish | 20–26 | Payouts, maturation, bank rail simulator, merchant risk policy; reconciliation, monitoring, Stripe adapter; chaos drills, SLO dashboards, load tests; `demo-up` / `demo-down`; write-ups, demo video | Two game-day reports, two public posts |

**Staff-level artifacts in `docs/`:** this doc and the ADRs; the failure-mode table (section 11); two game-day reports; a load-test report; a model card (data, features, evaluation, known biases including rule-decline selection bias and excluded fallback outcomes, cost curve, shadow comparison); a decision replay demo.

**Risks.** Scope creep → ship each phase to its gate; cut the console before tests or docs. Toy-like fraud data → train on public datasets (licenses checked), replay through Plumb's pipeline. PCI exposure → test tokens and synthetic data only.

## 15. Open questions

Nothing here blocks Phase 2's ledger and core work, except where marked. Each is settled when its phase forces it, by `/to-spec` or a new ADR.

### Payer risk, model and features (Phases 3–4)

- ~~LightGBM vs XGBoost~~ Settled ([#169](https://github.com/stvijayanand/plumb/issues/169)): LightGBM. Merchant context as features is still open.
- ~~The feature set, and the same feature definitions online (Redis) and offline (Parquet/DuckDB)~~ Settled ([#172](https://github.com/stvijayanand/plumb/issues/172)): `features-v1`, pure functions of the feature snapshot in the risk service's `risk.features`, used by both. The offline snapshots are rebuilt without Redis, and a test holds them equal to the ones the running service logs.
- ~~Whether the risk service counts each attempt in Redis during the call~~ Settled (#149): it does. One Lua call marks the attempt (`NX`), counts it and returns the counts before the rules read them, so a card-testing burst is declined at its threshold; a re-ask only reads.
- ~~Launch rule thresholds~~ Settled (#153): the five launch rules and their values are the rule set `rules-v3`, the first to run all five (`rules-v1` and `rules-v2` were the increments that added geography and velocity). The history rules read the payer's history, which the features consumer learns from captured card and succeeded ACH payments, and the snapshot holds what they read. They stay proposals until load and replay data exist, and a change is a new rule set version.
- The model's share of the risk budget (about 20 ms). How its top three feature contributions are computed within it is settled ([#173](https://github.com/stvijayanand/plumb/issues/173)): LightGBM's own SHAP values, on trees shallow enough (7 leaves) that one payment takes a few milliseconds on a laptop. The ARM demo machine is not measured yet.
- ~~Fallback outcomes excluded from training and the cost curve, or treated separately.~~ Settled ([#169](https://github.com/stvijayanand/plumb/issues/169)): excluded. The public data has none; labels from Plumb's own traffic will flag them.
- ~~**Shadow mode:** comparison window and label maturity for the go-live test; rule changes go through shadow mode too.~~ Settled ([#169](https://github.com/stvijayanand/plumb/issues/169), [#177](https://github.com/stvijayanand/plumb/issues/177)): the window is the held-out period, labels mature after 60 days, and a new rule set takes the same shadow path as a model.
- ~~**Cost model:** parameter values and the review-rate cap.~~ Settled ([#169](https://github.com/stvijayanand/plumb/issues/169), [#175](https://github.com/stvijayanand/plumb/issues/175)): the parameters are in `ml/src/fraud/cost-v1.json`, and the cap is 2% of payments, rules' reviews included. [The cost curve](cost-curve.md) chose the thresholds of `rules-v4`, which also raises the amount anomaly from 5 to 10 times the payer's median: at 5 the rules alone review more than the cap. It is a challenger, and goes through shadow mode like the score.
- ~~**Fraud training data:** dataset choice (IEEE-CIS, PaySim, ULB)~~ Settled ([#169](https://github.com/stvijayanand/plumb/issues/169)): Sparkov, simulated card transactions whose fields let Plumb's own features be computed. It is synthetic, and the model card will say so. Its source page licenses it as CC0. How it becomes Plumb payments, and what is left out of it, is in [`ml/README.md`](../ml/README.md).

### Review queue (Phase 4)

- ~~SLA length and console scope~~ Settled ([#170](https://github.com/stvijayanand/plumb/issues/170)): 24 hours on the simulated clock, then auto-void (card) or cancel (ACH); a thin server-rendered console.
- Delayed-label handling for chargebacks that arrive weeks later.
- ~~If a halted review-queue consumer can outlast it, the review queue parks the whole key instead of halting ([ADR 0009](adr/0009-transactional-outbox-to-kafka.md))~~ Settled ([#170](https://github.com/stvijayanand/plumb/issues/170)): a halt can outlast 24 hours, so it parks the whole key.

### Reconciliation (Phase 5)

- Break classes (missing, amount mismatch, duplicate, timing) and how breaks become tickets; the PSP settlement file and sponsor-bank FBO balance file formats.
- A name for the timing term between a refund on a settled payment and the PSP netting it.
- Stripe test-mode settlement data from balance transactions.
- Unknown outcomes still unresolved after the PSP's 24-hour idempotency window; an ACH return after a full refund (payer repaid twice); a refund that fails after succeeding; whether fees are kept on a payer ACH return.
- **The sweeper:** cadence and batching; it covers payments stuck in flight, unknown or *created*, failed post-PSP commits, and payouts in *send unknown* or *initiated* past a threshold.
- Payout reconciliation: payouts in transit against bank facts and the FBO balance file; the maturity-bucket identity, and an alert when the maturation run hasn't happened by payout time.

### Compliance monitoring (Phase 5)

- The rule set (structuring just under a threshold, velocity patterns) and its audit trail.

### Operations (Phases 3–5)

- SLO dashboards and OpenTelemetry tracing across the auth path.
- Alerts: outbox lag over 60 s; halted consumers and dead-letters; fallback rate and circuit-breaker settings; per-step latency shares; capture-worker lag nearing authorization expiry; payments stuck past the sweeper threshold; policy decisions (merchants elevated or held).
- Candidate drills beyond the two game days: a poison event that halts one consumer while another parks it; a demo walking a merchant up to held and back.

### Elsewhere

- **Hot-account fix:** sharded sub-accounts vs batched postings, chosen from load-test data.
- **Build setup (Phase 1):** monorepo layout and tooling (Gradle or Maven, Python packaging, CI).

## 16. Decision index

| Decision | Where it lives |
| --- | --- |
| Domain vocabulary | [`GLOSSARY.md`](../GLOSSARY.md) |
| ADRs 0001–0015 | [`docs/adr/`](adr/) |
| Chart of accounts and worked postings | [ticket](https://github.com/stvijayanand/plumb/issues/3), [prototype](https://github.com/stvijayanand/plumb/blob/prototype/chart-of-accounts/ledger/PROTOTYPE-postings.html) |
| Payment state machine | [ticket](https://github.com/stvijayanand/plumb/issues/12), [prototype](https://github.com/stvijayanand/plumb/blob/prototype/payment-state-machine/orchestrator/PROTOTYPE-payment-state-machine.html) |
| Payout state machine and bank rail simulator | [ticket](https://github.com/stvijayanand/plumb/issues/32), [prototype](https://github.com/stvijayanand/plumb/blob/prototype/payout-state-machine/payouts/PROTOTYPE-payout-state-machine.html) |
| Payout schedule and reserve configuration | [ticket](https://github.com/stvijayanand/plumb/issues/10), then ADR 0013 |
| Auth-path latency budget | [ticket](https://github.com/stvijayanand/plumb/issues/19); section 10 |
| Auth-path failure-mode table | [ticket](https://github.com/stvijayanand/plumb/issues/22); section 11 |
| Merchant risk policy thresholds and tier moves | [ticket](https://github.com/stvijayanand/plumb/issues/34); section 8 |
| Research: Stripe test mode | [findings](https://github.com/stvijayanand/plumb/blob/research/stripe-test-mode/docs/research/stripe-test-mode-psp-shape.md) |
| Research: TigerBeetle vs Postgres | [findings](https://github.com/stvijayanand/plumb/blob/research/tigerbeetle-vs-postgres/docs/research/tigerbeetle-vs-postgres-ledger.md) |
| Research: FBO and money transmission | [findings](https://github.com/stvijayanand/plumb/blob/research/fbo-money-transmission/docs/research/fbo-money-transmission.md) |
| Research: ACH returns | [findings](https://github.com/stvijayanand/plumb/blob/research/ach-returns/docs/research/ach-returns.md) |
| The full decision trail | [Wayfinder map: Plumb design doc v1 and fork ADRs](https://github.com/stvijayanand/plumb/issues/2) |
