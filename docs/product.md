# Product scope

A reviewer returns to a requirement after the drafting process has exited. They can ask a question without changing the draft, request a revision, compare versions and approve one. Only then does the business application request technical design using that exact version.

This roadmap describes intended behavior. The [README](../README.md) lists the features available in this version.

## Who does what

- The business application owns identity, business permissions, approval, rejection and the choice of the next step. Its users stay in that application.
- Kumo authorizes each request, selects the configured agent and environment, maintains the session and records the run and its outputs. Callers can submit work and query it without managing a session ID.
- A worker handles one attempt, returns progress and a result or failure, then releases its execution resources. Human review consumes no execution slot.
- Administrators manage versions, limits and troubleshooting. The [management console](console.md) versions skills and controls model and tool access. Model providers and existing delivery systems stay external.

## Delivery order

| Stage | User outcome | Reference |
| --- | --- | --- |
| Local demonstration | Resume work across processes and hand the approved draft to a different role | [Handoff replay](demo.md) |
| Environment trial | Observe the same handoff across real Jobs and Pods | [Cluster acceptance](../.agents/skills/acceptance/SKILL.md#cluster-handoff) |
| Runtime access | Submit and query runs through one business contract | [Business runs](access.md) |
| Administration | Manage agent definitions, sessions, environments and tasks, including task details | [Durable records](architecture.md#what-survives-execution) |

A pipeline adapter and restorable workspaces are optional extensions. The demo needs no workflow designer, production approval platform, persistent workspace or access to write business repositories.

See the [architecture boundaries](architecture.md) and [acceptance procedure](../.agents/skills/acceptance/SKILL.md).
