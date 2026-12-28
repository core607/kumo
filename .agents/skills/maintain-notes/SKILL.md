---
name: maintain-notes
description: Create, consolidate or retire decisions with lasting rationale.
---

# Keep decisions useful

Search the [index](../../../notes/README.md) and records for the same mechanism and alternatives. Update the owning record when possible. Keep local trade-offs in the PR.

Use `notes/<state>/YYYY-MM-DD-topic.md`. Describe the problem before the solution. Give real alternatives, costs, consequences and replayable verification. Use committed references. Index each active record.

- **proposed** records an unsettled design or accepted work awaiting delivery. State acceptance criteria and link the decision. Approval alone does not establish delivery.
- **implemented** describes the delivered decision, consequences and tests. On delivery, move and rewrite the proposal or fold its useful contents into existing records and remove the redundant file.
- **rejected** preserves the owner's reason for declining a still-plausible alternative. An unresolved question stays open.
- **archived** preserves retired history after redirecting live references. Freeze its contents.

Repair affected links and run `python scripts/check_repo.py`.
