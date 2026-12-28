# Kumo Agent Runtime

Read [product intent](docs/product.md), the [architecture map](docs/architecture.md) and the [decision index](notes/README.md) for the affected area. The [README](README.md) describes current capabilities. Keep project policy here, workflows in [skills](.agents/skills/) and rationale in notes. Edit each fact in its owning file.

## Kumo scope

Start with [the product scope](docs/product.md). The local handoff and cluster trial require separate evidence. Keep approval and routing decisions in the business application. Preserve the exact authorized artifact version across nodes. Distinguish durable sessions and results from short-lived workers.

Use Chinese for issue discussions to match the initial requirements. Use the [local handoff](docs/demo.md) for behavioral changes. Keep the HTTP replay independent of the server language.

## From goal to evidence

1. Start with the assigned outcome, user, boundaries and a way to observe success and failure. Track a long goal in an issue with linked work items, dependencies, owners, acceptance and open decisions. Reuse existing issues. Continue independent work when one item needs a decision.
2. Use [product review](.agents/skills/product-review/SKILL.md) to identify decisions outside the assignment. Get the owner's decision on the [decision issue](.github/ISSUE_TEMPLATE/decision.md) before implementing those choices. Settled work can proceed. Use [maintain notes](.agents/skills/maintain-notes/SKILL.md) for durable trade-offs.
3. Before coding or delegating, plan independently verifiable PRs with [pre-push checks](.agents/skills/pre-push-checks/SKILL.md). Give each one an owner, base, dependencies and acceptance check. Work in short-lived branches. Keep each change with its tests and affected documentation. After initialization, deliver through PRs.
4. Use [review](.agents/skills/review/SKILL.md) on the actual diff and [acceptance](.agents/skills/acceptance/SKILL.md) on the result. Resolve findings and recheck the current revision before merging. For authorized rollouts use [deployment](.agents/skills/deployment/SKILL.md).
5. Verify the integrated result against the original goal. Update the issue with the revision, replayable evidence, decisions, missing checks and residual risk. Distinguish merged, released, deployed and verified. Close work only when its agreed outcome is demonstrated.

## Repository checks

This comparison targets the java branch. Use Git, Python 3.10+, JDK 21 or later and Node.js 24.19+ with npm. Maven installs, builds and tests the Vue components. Edit the source in web/ and leave web/dist untracked. Run `./mvnw clean verify` and replay the executable JAR as documented in the README. Run `python scripts/check_repo.py` and `python scripts/test_pr_size.py` from the root. [Quality checks](.github/workflows/check.yml) must cover each implemented surface. Add executable checks with the first feature on that surface. A skipped or stale check supplies no evidence.

Use [find simplifications](.agents/skills/find-simplifications/SKILL.md) for cleanup and [prose standard](.agents/skills/prose-standard/SKILL.md) when writing. Edit skills in `.agents/skills`, then run `python scripts/check_repo.py --sync` to refresh the Claude pointers.

Keep credentials, private data and machine paths outside the tree and logs. Preserve the primary author and existing credits. End each commit message, PR body and final merge message with the following trailer once, separated from prose by a blank line. Verify each independently after writing.

```text
Co-authored-by: Hiyori <noreply@openai.com>
```
