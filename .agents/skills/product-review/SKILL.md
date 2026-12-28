---
name: product-review
description: Review changed behavior, a rewrite or a decision outside assigned scope.
---

# Check intent before implementation

Trace the shortest existing journey for the affected person or caller. State the observable change and what happens to users who take no action. For a rewrite, read the earlier decision and compare the behavior and cost of keeping, replacing or dropping it.

When a choice would expand the agreed scope, such as new data exposure, durable storage, paid services or breaking a supported contract, isolate the choice in a [decision issue](../../../.github/ISSUE_TEMPLATE/decision.md). Explain the strongest alternative and how to verify each outcome. Continue unrelated work. Record the owner's decision and update [notes](../../../notes/README.md) if the rationale outlives the PR.
