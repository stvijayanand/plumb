---
status: accepted
---

# The Java core owns the simulated clock and pushes each advance to the other processes

ADR 0013 puts the payout scheduler, the PSP simulator and event timestamps on one simulated clock, but Plumb runs as several processes: the Java core (orchestrator, ledger and payouts, sharing one Postgres), two PSP simulator instances, the bank rail simulator, and the Python services. We decided that **the Java core owns simulated time**: its current value is one row in the shared Postgres, the core reads it there, and an advance through the core's admin API pushes the new time to every other process that needs it. Simulated time is **frozen**: it moves only when advanced. We chose an owner inside the core because the core already shares one database, so it needs no new service and survives restarts. We chose frozen time because tests and drills then replay exactly, and demos are already driven by explicit advances. Decided in [#65](https://github.com/stvijayanand/plumb/issues/65).

## How time moves

- **One owner.** Only the core advances simulated time, forward only (`POST /admin/clock/advance` or `/set` on the core). A process with an owner configured takes its time from the owner and refuses to be advanced directly. A process run on its own, such as the PSP simulator in its tests, keeps its own clock and admin API, as today.
- **Pushes, retried.** For each advance the core pushes the new time to every registered process through that process's clock admin API. It retries each push until acknowledged. A push older than a process's time is acknowledged and changes nothing.
- **Pull at startup.** Every process asks the owner for the current time when it starts, so a process that was down catches up. A process applies everything that fell due on the way when it catches up, as the simulator already does on an advance, so a missed push delays facts but loses none.
- **Step by step.** An advance moves in steps, stopping at every business-day boundary on the way. A step ends only when every process has acknowledged it and every PSP fact the simulators report having emitted for that step is in the core's inbox. Only then does the core run its own jobs due at that instant: maturation, the payout run, authorization expiry, the review SLA. So a settlement or an ACH return on day 2 is applied before day 3's payout run, as ADR 0014's ordering needs. The wait has a limit, so one process down doesn't stop time for the rest: a step waits a configured time for each acknowledgement and for the facts (30 s each by default), then logs what is missing and runs its jobs anyway. A push not acknowledged by then goes on being retried in the background until acknowledged, or until a later push to that process carries it further. Only while a process is down, or its webhooks are lost, can a step's jobs run before its facts are applied. *(Amended by [Orchestrator: the simulated clock and card expiry](https://github.com/stvijayanand/plumb/issues/97).)* *Amended after [Sweeper recovers lost webhook-only PSP facts](https://github.com/stvijayanand/plumb/issues/119):* the orchestrator waits 5 s by default for a step's facts, since the sweeper's status query recovers a fact whose webhook was lost.

## What runs on which clock

**Simulated time** is business time: everything a demo or test wants to jump past.
- PSP and bank rail timing: ACH processing, return windows, authorization expiry, step-up give-up, settlement delay.
- Payout cadence, the delay after capture, maturation and reserve release.
- Failed-payment retry timing and the review SLA.
- The business date a reconciliation run covers. Batch jobs are given the business date they run for.
- Every event's `occurred_at` (ADR 0009).

**The wall clock** is operational time: everything measured in real seconds.
- Latency budgets and deadlines on the auth path.
- The 30 s idempotency lock, the 7-day idempotency record purge, the stuck-payment sweeper's thresholds. These are its thresholds for a payment stuck on Plumb's next move; how long a payment or refund may wait on a PSP fact that comes only by webhook before the sweeper queries the PSP is business time, on the simulated clock, as the PSP's own timings are (a step-up's 15 minutes, an authorization's 7 days, ACH business days). *(Amended by [Sweeper recovers lost webhook-only PSP facts](https://github.com/stvijayanand/plumb/issues/119).)*
- Retry backoff, webhook delivery backoff, signature timestamps.
- Payer-risk velocity counters in Redis, which rely on Redis key expiry.

## Considered options

- **A clock service that every process reads.** Rejected: one more container and a runtime dependency on the auth path and in every test, to solve a problem the shared Postgres already solves for the core.
- **A script that pushes to every process, with no owner.** Rejected: no process knows the true time, a failed push leaves processes out of step with nobody to notice, and the core's daily jobs couldn't wait for the simulators' facts.
- **Time that ticks from an offset** (simulated now = wall clock + offset). Rejected: timestamps differ on every run, so drills don't replay and tests can't assert times, for the small gain of minutes passing on their own in a demo.
- **An advance that fails unless every process acknowledges it.** Rejected: one process down would stop time for all. Retries and the startup pull give the same eventual state without blocking.
- **Payer-risk velocity windows on simulated time too.** Rejected: the risk service would have to read the clock on the latency path and give up Redis key expiry. A demo that needs to show a velocity window passing can wait it out in real time.

## Consequences

- **Many events share a timestamp** between advances, because time stands still. Consumers order events by `aggregate_version` (ADR 0009), never by `occurred_at`.
- **Every process that needs business time gets a clock admin API and an owner URL.** The PSP simulator already has the API. It still needs the startup pull, refusing direct advances when it has an owner, and reporting the PSP facts it emitted in its advance answer, so the core can tell when a step's facts have arrived (#66).
- **Java modules read time through one clock interface**, backed by the Postgres row in the core and by an in-memory clock in single-process tests.
- **A process is briefly behind while a push is retried.** Anything it does in that window uses the older time. This is accepted, because each step waits for every acknowledgement before the core's jobs run, up to the step's time limit above.
