# Runtime language

## Problem

The [first handoff](../../docs/demo.md) must be repeatable across short-lived workers. A Java team also needs a way to evaluate maintenance and integration costs.

## Decision

Use Go on the main line. Package the local server and worker in one executable, with a separate worker process per call. Build the main review page in React and the Java branch's page in Vue 3. Maintain each component tree separately. Keep the [demonstration contract](../../docs/demo.md) and [black-box replay](../../scripts/verify_handoff.py) independent of the implementation language.

## Alternatives and consequences

Java matches the team's existing skills. Evaluate it on a separate branch using the same business scenario. A single Go executable simplifies the local demonstration and avoids requiring a JVM on the main line. Maintaining two implementations adds drift risk. Compare observable behavior with the shared replay before carrying changes across branches.
