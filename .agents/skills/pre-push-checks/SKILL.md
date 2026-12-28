---
name: pre-push-checks
description: Split a goal before delegation and verify a branch for PR delivery.
---

# Prepare a reviewable change

Plan one observable outcome per PR, with its issue or scope, owner, base, dependencies, risks and acceptance check. Separate mechanical work from behavior. Use isolated branches or worktrees for concurrent edits. A dependent branch can target its predecessor. Recheck the full diff when the base moves.

Fetch the actual base. Inspect staged, unstaged and untracked files, then stage only intended paths. Run the [repository checks](../../../AGENTS.md) and the affected application tests on this revision. Use the fetched target in place of origin/main in these checks.

```sh
python scripts/check_pr_size.py origin/main --cached
git diff --cached --check
```

After committing, run `python scripts/check_pr_size.py origin/main HEAD`. The full diff warns above 500 review lines or 25 files and fails above 1,000 lines. Explain inseparable warnings. Split oversized PRs without dropping tests. More commits do not shrink a branch.

Fill the [PR evidence table](../../../.github/pull_request_template.md). Respond to findings, verify the required jobs and the quality result on the current PR revision, then verify the merge SHA and attribution. Failed, missing, cancelled or skipped required jobs block delivery. Check any deployment separately.
