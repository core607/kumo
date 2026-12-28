---
name: review
description: Review a proposed change for correctness, safety and evidence.
---

# Review the candidate

Confirm the actual base and head. Read the diff, affected callers and owning contracts, including linked decisions. For review-only work, return findings without editing.

Trace success and failure across both sides of each changed interface. Check who can invoke it, which state is authoritative, when changes become durable, concurrent attempts, cancellation, retries, resource limits and cleanup. Follow errors to what the user observes. Check that tests fail for the intended reason.

For Kumo, follow the authorized project, requirement and node into the selected session. Verify that an artifact reference selects the exact approved revision even after a later edit. Trace retries, late worker reports and cancellation to the durable run state. Check both cross-project denial and same-project isolation between nodes. A caller's idempotency key must not alias a different payload.

For each material issue give location, trigger, consequence and evidence. Verify automated suggestions against the code. Identify gaps even if there is no blocker. Recheck affected paths after fixes.
