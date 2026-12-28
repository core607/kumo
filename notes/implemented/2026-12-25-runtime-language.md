# Runtime language

## Problem

The [first handoff](../../docs/demo.md) must be repeatable across short-lived workers. A Java team also needs a way to evaluate maintenance and integration costs.

## Decision

Use Go on the main line. Its local server and worker share one executable. This branch uses Maven to package the Java server and worker into one executable JAR. The server starts a separate worker JVM per call. Build this branch's review page in Vue 3 and the main branch's page in React. Maintain each component tree separately. Keep the [demonstration contract](../../docs/demo.md) and [black-box replay](../../scripts/verify_handoff.py) independent of the implementation language.

## Alternatives and consequences

Java matches the team's existing skills. The java branch exercises the same business scenario. A single Go executable simplifies the local demonstration and avoids requiring a JVM on the main line. Maintaining two implementations adds drift risk. Compare observable behavior with the shared replay before carrying changes across branches.
