---
status: accepted
---

# Rules only at launch; rules and model each propose, and the most restrictive wins

Payer risk decisioning goes live in Phase 3 with **rules only**. The scoring model joins in Phase 4, and only after shadow mode shows it earns its place. Once the model is live, the rules and the model each propose a risk decision **independently**, and the risk service returns the most restrictive one. We chose rules first because a model trained on a public dataset has no evidence that its score means anything for Plumb's payers. Rules need no labels, explain themselves, and give the model a live baseline to beat. We chose independent proposals because adding the model can then only tighten decisions, never loosen a rule, and because either half can be shadowed, changed or removed alone.

## How a decision is made

- **Order of severity:** decline > review > step up > approve. When review and step up both fire on a card, the attempt goes to review without authentication: an analyst sees more than authentication proves. On ACH, step up becomes review ([ADR 0010](0010-synchronous-risk-check.md)).
- **Each rule has one fixed action.** The launch set:

  | Rule | Action |
  | --- | --- |
  | Velocity, extreme (card testing: many attempts or cards from one payer in minutes) | decline |
  | Velocity, elevated | step up |
  | New payment method + large amount | step up |
  | Mismatched geography (card country vs payer country) | step up |
  | Amount anomaly (far above this payer's usual amount) | review |

  Only near-certain abuse is declined outright. Doubts about *who is paying* go to step up, which a genuine payer passes. Doubts about *whether the payment makes sense* go to an analyst.
- **The score proposes through three ascending thresholds**: approve, step up, review, decline. The cost curve chooses them, and the decline threshold starts conservative.
- **Rule set.** Rules are Python in the repo. Their thresholds and actions, and the score thresholds, sit in one versioned config. Code and config are deployed together as one immutable rule set version, changed only by pull request.

## Reason codes and replay

- Every rule that fired logs a stable reason code (e.g. `VELOCITY_EXTREME`), not just the one that won. The model adds a band code (e.g. `MODEL_SCORE_REVIEW`) and its top three feature contributions.
- The decision log and the ops console show everything. The payment API gives the merchant only the outcome and a generic reason (`risk_declined`), so probing the API teaches a fraudster nothing.
- **Replay** re-runs the logged rule set version and model version on the logged feature snapshot and must reproduce the decision and its reason codes. It proves the decision followed from its inputs, not that the inputs were right. Checking the inputs is an online-vs-offline feature comparison.

## Considered options

- **Rules plus model from day one.** Rejected: no evidence the score fits Plumb's traffic, and no baseline to compare it against.
- **Rules only, permanently.** Rejected: rules handle combinations of weak signals badly, and the outline's cost curve and shadow comparison need a model.
- **Score as a rule input** (e.g. "score > 0.7 and new payment method → review"). Rejected: thresholds would be scattered across rules, so the cost curve would have no single threshold to optimise.
- **Rules as model features, the model alone decides.** Rejected: no guaranteed hard block, and no decision at all without the model.
- **Rules in a runtime-editable table or a rules engine.** Not chosen for one operator. Tightening a rule during an attack takes a deploy. A runtime table is the named upgrade if analysts ever change rules themselves.

## Consequences

- **A good score can't rescue a payer from a strict rule.** The fix is to change or retire the rule, through shadow mode like any other candidate.
- **Model failure is not an outage.** If the model can't load, or inference exceeds its share of the budget (about 20 ms of the 50 ms), the risk service decides on rules alone, adds `MODEL_UNAVAILABLE` and alerts. That is still a risk decision; the fail-open/closed fallback applies only when the risk service doesn't answer.
- **The review cap (about 2%) is a target, not a runtime limit.** It constrains threshold choice and raises an alert when exceeded. Enforcing it at runtime would make a decision depend on queue state, which the feature snapshot doesn't record, and break replay. Overflow ends in SLA expiry and auto-void, as already defined.
- **The model goes live** when rules plus model cost less than rules alone, at the chosen thresholds, within the review cap and the latency budget, measured on labels old enough to trust. The window and numbers belong to shadow mode.
- **Rule declines produce no labels.** Later models learn only from traffic the rules let through. We accept this selection bias rather than approving a random share of suspicious payments, and the model card states it.
