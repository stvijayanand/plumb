---
status: accepted
---

# A maturing sub-account enforces the delay after capture

A merchant tier's delay after capture (T+2 business days established, T+7 new; [ADR 0013](0013-tiered-payout-schedule-on-simulated-clock.md)) has to keep funds that settled too recently out of a payout run. The simulated PSP settles at T+1, and payouts take the whole available balance, so without a mechanism a merchant is paid at T+1 whatever its tier. We add a third merchant payable account, **maturing**, between unsettled and available: settlement credits maturing, and a daily **maturation run** moves funds maturing → available on their **maturity date**. Available keeps its meaning from [ADR 0001](0001-unsettled-and-available-ledger-sub-accounts.md), the only balance eligible for payout, so the payout amount is still one balance row read under the lock in the initiation transaction. Decided in [How the payout delay after capture is enforced](https://github.com/stvijayanand/plumb/issues/51).

## The rules

- **Maturity date.** Each capture gets one when it posts: its calendar date plus its tier's delay in business days, a weekend capture counting from the next Monday (so Friday, Saturday and Sunday captures all mature on Tuesday for an established merchant). It is fixed at capture and never recomputed, like the reserve percentage: a merchant that graduates keeps T+7 on earlier captures, and escalation level never changes it.
- **Settlement credits maturing.** One settlement entry: Dr unsettled for the merchant's net / Cr risk reserve for the holdback / Cr maturing for the rest ($1,000 example: 960 / 96 / 864). A capture whose maturity date has already arrived when settlement lands (common for ACH, whose settlement waits out the return window) is credited to available directly.
- **Maturation run.** Daily on the simulated clock, at the start of the business day and before that day's payout run: one entry per merchant, Dr maturing / Cr available, for everything maturing that day or earlier.
- **Holdback comes out of maturing** inside the settlement entry, so held-back money never passes through an eligible balance and its 30-day release still counts from settlement. **Release** posts risk reserve → available directly. A **payout return** credits available, since that money was already eligible.
- **Maturity buckets.** Each merchant's maturing balance is tracked as buckets, one per maturity date. Settlement adds each capture's net, less its holdback and same-batch refunds on that payment, to its date's bucket. A refund or payer return on a payment still maturing takes from that payment's bucket; any other debit of maturing (a waterfall step, or recovery of due from merchant) takes from the soonest-maturing bucket first. The buckets always sum to the maturing balance, a checked identity like the balance rows of [ADR 0004](0004-postgres-ledger-journal.md).
- **Waterfall** ([ADR 0006](0006-negative-balance-policy.md)): a reversal first debits wherever its payment's money is (unsettled, maturing or available), then **available → maturing → unsettled → risk reserve**, then due from merchant: money closest to being paid out goes first.
- **Recovery at settlement.** Due from merchant is repaid out of the settlement credit before anything reaches maturing. Maturation is an internal move, not a credit, and repays nothing.

## Considered options

- **Delay the settlement posting** until the maturity date. Rejected: once the PSP has paid into the FBO account, FBO cash would exceed available + reserve + in transit for the whole delay ([ADR 0005](0005-fbo-funds-as-agent-of-payee.md)), and unsettled would no longer mean "the PSP hasn't paid yet".
- **Compute the eligible amount at payout initiation**: available minus credits from captures younger than the delay. Rejected for ADR 0001's reasons: eligibility becomes a scan and sum instead of one locked balance row, and once a refund debits available there is no answer to whether it consumed young or mature funds.
- **A maturing sub-account (chosen).** Every change in eligibility is a journal entry, available stays a single-row read, and the cost is one more account per merchant and a bucket record beside it.

## Consequences

- **Four merchant payable accounts:** unsettled, maturing, available, plus risk reserve and payouts in transit beside them. Maturing carries `CHECK (balance >= 0)` like the others.
- **The FBO identity gains a term:** FBO cash = Σ(available + maturing + risk reserve + payouts in transit).
- **Supersedes two rows of the chart-of-accounts postings** in [Chart of accounts and worked postings for every flow](https://github.com/stvijayanand/plumb/issues/3): settlement is unsettled → maturing (not available), and holdback is maturing → risk reserve (not available → risk reserve). The prototype is not edited.
- **More entries per payment** (one maturation per merchant per day, batched), adding a little to the hot-account load the load tests are meant to find.
- **A missed maturation run delays payouts but never overpays;** reconciliation checks the bucket identity, and a run that hasn't happened by payout time is an operational alert.
- **Amends** ADR 0001 (the payable splits three ways), ADR 0004 (`CHECK` on maturing), ADR 0005 (FBO identity), ADR 0006 (waterfall and recovery point) and closes ADR 0013's open item.
