---
status: accepted
---

# The payout schedule is tiered configuration in a table, read on a simulated clock

A merchant's payout cadence, delay after capture and risk reserve are **configuration, not code**: one row per merchant tier (new / established) in a table, plus a per-merchant override, so changing timing needs no deployment. The payout scheduler never reads the wall clock; it reads time through a **clock interface**, so the demo can advance simulated days in seconds and a test can jump straight to day 31 to check a reserve release. We chose tiers because new merchants are the unknown risk and should wait longer and leave money behind, while established merchants shouldn't pay for that. We chose a simulated clock because every interesting payout behaviour (a weekly run, a 30-day release, a return days after a payout) is invisible in a demo or test that runs in real time. Decided in [Payout schedule and reserve configuration](https://github.com/stvijayanand/plumb/issues/10).

## The tiers

| Setting | Established merchant | New merchant (first 30 days) |
| --- | --- | --- |
| Cadence | Daily | Weekly |
| Delay after capture | T+2 business days | T+7 business days |
| Risk reserve | 0% | 10% of each capture's net, released 30 days later |

The values are illustrative, loosely based on common payment-platform behaviour; real platforms tune them by risk and contract.

- **Cadence.** Daily runs often enough to demo; weekly for new merchants adds a second case to test for little extra code.
- **Delay.** The simulated PSP settles at T+1 and payouts draw only from the available balance ([ADR 0001](0001-unsettled-and-available-ledger-sub-accounts.md)). One more business day gives T+2 from capture. That buffer is where most early refunds and disputes land, so it limits negative balances ([ADR 0006](0006-negative-balance-policy.md)), and it covers business-account ACH returns, which mostly arrive within 2 banking days. New merchants wait longer because their refund behaviour is unknown.
- **Risk reserve.** Each capture holds back the tier's percentage of **net**, what the capture put into the merchant's payable after the platform fee and same-batch refunds, never below zero ([Chart of accounts and worked postings for every flow](https://github.com/stvijayanand/plumb/issues/3)). Holdback moves available → risk reserve, and release moves it back, as posted entries. Real platforms often hold longer; 30 days keeps a six-month simulation meaningful. *(Payout schedule and reserve configuration said "10% of each capture"; the chart of accounts later fixed the base as net, and net is what holds.)*
- **The table** holds, per tier: cadence, delay days, reserve percentage and reserve duration.

## Who may change what

The per-merchant override is **not** a free-form override of every setting ([ADR 0002](0002-merchant-risk-rules-policy.md)):

- **Tier and payout holds change only through the merchant risk policy**, as recorded policy decisions with their reasons. The policy graduates a new merchant to established after 30 days if its refund rate is below a threshold and it has had no chargebacks; a refund or chargeback rate above a threshold raises the reserve (e.g. to 25%) or places a payout hold. The override can change neither tier nor holds.
- **The reserve has a floor, not an owner.** The override may set a reserve (for example one agreed in a merchant's contract), recorded with who set it and why. The effective reserve is the higher of the policy's reserve and the override: an override can tighten a reserve but never loosen one, and only a policy decision can take a merchant below its tier default.

## Smaller rules

- **Minimum payout.** An available balance under $10 is not paid out; it is carried forward to the next payout run.
  - *Amended after [Payout state machine and bank rail simulator](https://github.com/stvijayanand/plumb/issues/32):* the run still creates the merchant's payout for that run date, which ends as *skipped* with its reason and posts nothing. The same applies to a payout hold or a blocked bank account, so every run leaves a record of why a merchant was or wasn't paid.
- **Business days are weekdays only, with no holidays.** A known simplification: a real ACH calendar skips Federal Reserve holidays, so a real "T+2 business days" is sometimes longer than Plumb's. The same calendar serves every business-day rule in Plumb, including the 5-business-day due-from-merchant debit in ADR 0006.
- **One clock.** The PSP simulator runs on the same simulated clock as the payout scheduler, for authorization expiry, settlement delay, ACH processing and return windows ([ADR 0008](0008-one-psp-interface-simulator-first.md)), and event timestamps are on it too ([ADR 0009](0009-transactional-outbox-to-kafka.md)). Advancing a day moves settlement, returns, reserve releases and payouts together.
  - *Amended by [ADR 0015](0015-core-owns-the-simulated-clock.md):* across processes, the Java core owns simulated time and pushes each advance to the other processes. Time is frozen between advances, and only business time is simulated: latency budgets, locks, backoff and Redis velocity counters stay on the wall clock.

## Considered options

- **Hard-coded values.** Rejected: every change to a delay or percentage needs a code change and a deployment, a merchant's contract terms couldn't be expressed, and the merchant risk policy would have nothing to act on but code paths.
- **One global schedule for every merchant.** Rejected: either new merchants are paid as fast as established ones, leaving bust-out exposure covered by nothing, or established merchants wait and leave money behind for a risk they've already disproved. Tiers also give the merchant risk policy its main lever: moving a merchant between them.
- **Real time.** Rejected: a 30-day reserve release or a weekly run could only be shown by waiting, and tests would sleep or mock time piecemeal. With one clock interface, the demo and tests advance simulated days, and the PSP simulator's settlement and return windows stay in step with the scheduler.

## Consequences

- **Consumer ACH return tail is not covered.** Plumb's payers are businesses, so the 60-day R10/R11 tail mostly doesn't apply, and a 30-day reserve wouldn't cover it anyway. No extra mechanism for it now.
- **Bust-out exposure for new merchants** is bounded by what the T+7 delay and the 10% reserve still hold (ADR 0002).

## Settled after this ADR

*Amended after [Merchant risk policy thresholds and tier moves](https://github.com/stvijayanand/plumb/issues/34):*

- **Kinds of day.** Delays after capture count business days: new merchants wait **T+7 business days**. Windows count calendar days: the 30-day new-merchant period, the 30-day reserve release and the policy's rate windows; a release falling on a weekend posts on the next business day.
- **Graduation** happens at the first daily policy run on or after day 30 at which the merchant has normal escalation, at least 20 transactions, a refund rate under 5%, no chargebacks, no unauthorized ACH returns and no covered shortfall. Otherwise it stays new.
- **No demotion.** The policy tightens a merchant through its escalation level instead ([ADR 0002](0002-merchant-risk-rules-policy.md)): elevated raises the reserve to 25%, held places a payout hold.
- **The reserve percentage is fixed per capture** when its holdback posts. A change in escalation affects later captures only, and each holdback keeps its own 30-day release.

## Open, not decided here

- **How the delay after capture is enforced against the available balance.** Settlement lands in available at T+1, and the worked postings pay out the whole available balance, so a T+2 (or T+7) delay needs a mechanism that keeps funds settled too recently out of a payout run. Not decided anywhere yet; raised as its own ticket, [How the payout delay after capture is enforced](https://github.com/stvijayanand/plumb/issues/51).
  - *Decided in [How the payout delay after capture is enforced](https://github.com/stvijayanand/plumb/issues/51):* settlement credits a **maturing** sub-account, and a daily maturation run moves each capture's funds to available on its maturity date (capture date + the tier's delay in business days, fixed at capture) ([ADR 0014](0014-maturing-sub-account-enforces-payout-delay.md)).
