# Local order export handoff

Build the [executable](../README.md) and run `bin/kumo --port 8787 --data .kumo-demo` from the checkout. Use `bin/kumo.exe` on Windows. The first line gives the loopback address. Use a new data directory for a fresh case. Only one process may own a directory.

This is one scripted requirement, REQ-42. All local clients share it. Use disposable data only. The endpoint has no account system. It accepts two form fields, `action` and decimal `version`, with content type `application/x-www-form-urlencoded`. The actions select fixed instructions.

| Request | Action | Version | Observation |
| --- | --- | --- | --- |
| POST /runs | draft | 0 | The analyst creates v1. |
| POST /runs | ask | 1 | The analyst answers without changing v1. |
| POST /api/review | return | 1 | The example application records feedback. |
| POST /runs | revise | 1 | The analyst reads v1 and feedback to produce v2. |
| POST /api/review | approve | 2 | The example application records its choice. |
| POST /runs | design | 2 | A new worker reads the exact approved text. |

Submission returns 202 with a run ID. Poll `GET /runs/{id}` until the run finishes. Repeating the same action and input version returns the original run with 200. Stale approvals and design before approval return 409. `GET /api/case` returns the example application's drafts, review state and run history. The review routes simulate the business application and stay outside the general runtime contract.

The server records a running attempt before spawning a worker and replaces the snapshot after collecting its result. It marks an unfinished attempt failed on restart without guessing when it exited or retrying it. Use a fresh directory to repeat a failed fixture.

[The replay](../scripts/verify_handoff.py) checks the real HTTP and process boundaries, including a restart between the question and revision. The model output is scripted. No business repository, real approval system, cluster, model or order export is involved.
