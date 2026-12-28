# Local order export handoff

Build the [executable JAR](../README.md) and run `java -jar target/kumo.jar --port 8788 --data .kumo-java-demo` from the checkout. Go and Java share the six-step example. Java writes also require the case identity described below. Keep the data directories separate. The first line gives the loopback address. Use a new data directory for a fresh case. Only one process may own a directory.

This is one scripted requirement, REQ-42. All local clients share it. Use disposable data only. The endpoint has no account system.

Read `GET /api/case` before making a decision. Submit the displayed snapshot's `caseId` alongside `action` and decimal `version` as `application/x-www-form-urlencoded`. The server rejects a missing or different identity with 409 before evaluating a replay. An old two-field client must refresh and supply the identity. Never fetch a newer ID just to retry a write. The ID binds a view to a saved case and grants no permissions. A pre-upgrade snapshot acquires its ID on first load and keeps its existing drafts and history.

| Request | Action | Version | Observation |
| --- | --- | --- | --- |
| POST /runs | draft | 0 | The analyst creates v1. |
| POST /runs | ask | 1 | The analyst answers without changing v1. |
| POST /api/review | return | 1 | The example application records feedback. |
| POST /runs | revise | 1 | The analyst reads v1 and feedback to produce v2. |
| POST /api/review | approve | 2 | The example application records its choice. |
| POST /runs | design | 2 | A new worker reads the exact approved text. |

Submission returns 202 with a run ID. Poll `GET /runs/{id}` until the run finishes. Repeating the same action and input version returns the original run with 200. Stale approvals and design before approval return 409. `GET /api/case` returns the example application's drafts, review state and run history. The review routes simulate the business application and stay outside the general runtime contract.

The server records a running attempt before spawning a worker and replaces the snapshot after collecting its result. It marks an unfinished attempt failed on restart without guessing when it exited or retrying it. After a failed question the reviewer can still return v1, revise and finish. The failed attempt stays visible. For a failed draft, revision or design, start a fresh example in another directory.

The [Chrome regression](../scripts/verify_review.py) runs against the packaged server with disposable data. With Google Chrome installed and Playwright 1.58.0 in an isolated Python environment, run `python scripts/verify_review.py java -jar target/kumo.jar`. It holds Enter across decisions, switches cases on the same port with an old tab open, and kills a disposable server during a question.

[The replay](../scripts/verify_handoff.py) checks the real HTTP and process boundaries, including a restart between the question and revision. The model output is scripted. No business repository, real approval system, cluster, model or order export is involved.
