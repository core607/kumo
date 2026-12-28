# Runtime boundaries

This is a design map for the [initial requirements](product.md). The [local demonstration](demo.md) implements one fixed handoff with a Vue 3 review page packaged by Maven alongside a Java 21 HTTP service, a JSON snapshot and a fresh JVM per run. [Business runs](access.md) add authenticated loopback clients and durable sessions. The [management console](console.md) provides configuration, authentication, role checks and auditing. Optional MySQL and Kubernetes adapters have separate deployment requirements.

## One request, one run

1. The business application submits a requirement, step and instruction under an authorized identity. Kumo checks the project, node and any referenced input before dispatch. The caller receives a run ID and can query it later.
2. Kumo resolves the current session within the authorized project, requirement and node. It pins the agent configuration, allowed tools, execution environment and input versions. A question can add a message without producing a revision.
3. A short-lived worker receives only its assigned attempt and inputs. It reports progress and returns its result. Kumo records the result durably before reporting success. A successful process exit alone leaves delivery unproven.
4. After approval the business application submits a separate design request. The design session receives the authorized, fixed artifact version. Earlier chat and later draft revisions stay outside its input.

## What survives execution

| Record | Lifetime and ownership |
| --- | --- |
| Session | Kumo retains the conversation across attempts and restarts. An explicit restart of the conversation selects a new session for that node. |
| Run and attempt | The run represents one submitted operation. A retry gets a distinct attempt. A late callback cannot revive a cancelled run or change a new session. |
| Artifact | An immutable version links its producing run and input versions. Readers need access to the project and the artifact. |
| Working directory | Temporary by default. Archived results must remain available after cleanup. |

## Execution environments

Start with local child processes. The separate [cluster trial](../.agents/skills/acceptance/SKILL.md#cluster-handoff) follows dispatch through Job creation, Pod scheduling, worker startup, result reporting and exit. The worker uses limited credentials to reach Kumo. The runtime owns access to durable state. Keep the caller contract stable when changing execution environments.

Test the [failure paths](../.agents/skills/acceptance/SKILL.md) at the real boundary. Record lasting decisions in the [decision index](../notes/README.md) as choices are settled.
