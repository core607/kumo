---
name: deployment
description: Plan and verify an authorized release, rollout or recovery.
---

# Verify a specific release

Establish the authorized target, exact tested revision, artifact identity, prerequisites, owner of state and rollback or recovery path. For persistent changes rehearse restoration in isolation and assess compatibility before migration. Stop before destructive actions outside the assignment.

Use the project's release mechanism. Keep deployment authority and secrets outside untrusted PR jobs. Check the job result, the version actually serving or installed and one real user journey. A merge or a published artifact alone does not prove the target changed.

For a worker rollout, distinguish the runtime revision from the worker image actually launched. Check that a running attempt retains its assigned configuration and that a replacement worker cannot claim its result twice. Record evidence for the specific execution backend used.

On failure contain the impact, preserve sanitized diagnostics and use only an authorized recovery path. Recheck version, retained data and service behavior. Record the observed result and unresolved risks.
