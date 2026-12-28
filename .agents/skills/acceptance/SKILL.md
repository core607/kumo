---
name: acceptance
description: Verify a user outcome independently of the implementation plan.
---

# Demonstrate the result

Start from the original goal and a clean fixture. Define actor, starting state, real entry point, action and expected observation. When practical use a fresh reviewer or client with the requirement and candidate revision, without the implementer's conclusions.

Observe the result outside the operation that claimed success. Read a saved value in a fresh process, inspect the rendered view in a browser, install the built artifact or call the public interface. Try the nearest plausible failure and check what remained unchanged. For access changes repeat as another principal and after revocation.

## Local handoff

Replay [the order export scenario](../../../docs/demo.md) in a disposable project. Capture the run, role, input version, execution identity and exit for each of the four runs. Observe the intervals between runs to verify that no worker waits for a human.

1. Draft v1 for exporting only the orders the caller may view, excluding phone numbers. Ask about adding phone numbers. Reopen the page and compare the saved draft with v1. The question must leave its version and contents intact.
2. Return v1 for removal of the amount column. Request a revision with a maximum of 500 rows per export. Inspect v2 and compare it with v1. Returning the draft alone must not start design. An obsolete page must fail to approve v1.
3. Approve v2 and replay the same submission. Confirm a single design run. Inspect the input at the worker boundary and trace its output back to v2. Check that the question and v1 were excluded.
4. Inspect both v2 and the design for the required exclusions of phone number and amount. The design must specify success at 500 rows and a narrower filter at 501. This checks the design document, without requiring an export implementation.

## Cluster handoff

For [the Job trial](../../../docs/architecture.md#execution-environments), correlate each attempt with the actual Job and Pod, then observe result persistence and worker exit separately. Verify a new Pod resumes the intended session. Exercise duplicate reporting, interruption and cancellation. Separate real cluster, CLI, model and simulated observations. Keep private inputs and credentials out of evidence.

## Evidence

Record the revision, replayable steps, actual observations and unverified paths. Re-run the combined journey on the integrated revision before closing its goal. A screenshot alone cannot demonstrate persistence or isolation.
