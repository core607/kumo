# Business runs

Build with the README and run `python -B scripts/verify_access.py java -jar target/kumo.jar`.
This creates two isolated application credentials, switches between one-shot JVM and Python
probes and restarts the server on the same directory. Neither probe calls a model. The
[client and sample settings](../scripts/verify_access.py) use only the two routes below.

To try your own caller, put the following JSON in a private file. Set `KUMO_ACCESS_FILE`
to its path and set `KUMO_CLIENT_DEMO` separately to a unique random secret of at least 16
characters. Start the JAR from the repository root. Setting the file disables the legacy order UI and its case store. Omit the file to run the example and [management console](console.md), which use separately configured application keys for business runs.
The local default is `jvm-probe`. For `KUMO_ACCESS_PROVIDER=python-probe`, set
`KUMO_PYTHON` to the Python 3.10+ executable if python3 is unavailable.

```json
{
  "applications": [{
    "id": "docs", "credential": "KUMO_CLIENT_DEMO", "enabled": true, "quota": 2,
    "routes": [{"projectId": "alpha", "node": "review", "agentId": "reader", "source": null}]
  }],
  "agents": [{
    "agentId": "reader", "agentVersion": 1, "environmentId": "local", "environmentVersion": 1,
    "timeoutSeconds": 15, "model": "", "guidance": "Check completeness"
  }]
}
```

```sh
curl -H "Authorization: Bearer $KUMO_CLIENT_DEMO" -H 'Content-Type: application/json' \
  -H 'Idempotency-Key: submit-1' -d '{"projectId":"alpha","requirementId":"R7","node":"review","instruction":"Review booking rules"}' \
  http://127.0.0.1:8787/runs
curl -H "Authorization: Bearer $KUMO_CLIENT_DEMO" "http://127.0.0.1:8787/runs/$RUN_ID"
```

Use the returned runId as RUN_ID. GET returns an array of steps. Poll until each has a result.
Reuse the key to recover a lost response. A changed payload under that key returns 409.
Use a new key for another turn, intent `ask` to leave the draft intact or restart `true`
for a fresh session. A concurrent write to the same session returns 409. A role change
starts a fresh session. History uses up to 12 recent turns and 16,000 UTF-16 units,
flags omissions as truncated and retains the draft. Explicit restart excludes old turns.

To hand off a selected revision, add a second route with source `review` and send that
revision's artifactId on the second node. The caller decides approval. References require
the same application, project, requirement and permitted source node. A missing or inaccessible
run returns 404.

## Replace bindings while running

Keep `KUMO_ACCESS_FILE` on local storage under the trusted operator's control. Write the
complete JSON to a private temporary file in the same directory, then atomically replace
the configured file (for example with Python's `os.replace`). Keep application IDs stable.
To add a role, add its agent entry and update the target route's agentId together.
Increment agentVersion and environmentVersion when changing those definitions. Environment
variables, including credential values and the provider, still require a process restart.

Each HTTP request loads the file. A missing or invalid file returns 503 until repaired.
A configuration change during an upstream lookup rejects the submission with 409.
Retry with the same key. After a rebind an authorized replay still returns the original
run. New keys use the new binding. Queued work keeps its original agent, environment and
history, subject to current permissions and quota at dispatch.

Disabling the application returns 401. Removing a project, node, required source or
material grant blocks affected replays (403) and hides affected batches (404), including
later turns that depended on the removed input. A new authorized turn starts clean.
Run `python -B scripts/verify_live_config.py java -jar target/kumo.jar` to observe the
pinned worker inputs and verify recovery after an unsuccessful process exit.

A queued step without permission fails before a worker starts. A worker already running
can finish. Revocation does not erase stored data.

Run `python -B scripts/verify_live_config.py java -jar target/kumo.jar` for an isolated
rebind and revocation check with a queued Python probe.

## Resolve current nodes

For an application that owns a lookup endpoint, set its optional lookup object as below.
The operator sets `KUMO_ORIGIN_DOCS` to an HTTPS origin without a path or trailing slash
(HTTP is limited to 127.0.0.1 for tests). The server sends an optional
`KUMO_UPSTREAM_DOCS` bearer token only to that origin. Use a read-only service identity
scoped to this application. Treat title and revision as non-secret display metadata.

```json
{
  "service": "DOCS", "path": "/projects/{projectId}/tasks/{requirementId}",
  "projectField": "data.project", "idField": "data.id", "titleField": "data.title",
  "revisionField": "data.revision", "nodesField": "data.currentNodes",
  "stateField": "data.status", "states": ["active", "returned"],
  "materialField": "data.approvedText"
}
```

Submit only projectId and requirementId with the same headers. The host decides when to submit.
The server verifies the returned IDs, revision and optional status filter. The nodes field
accepts one string or a list. **Omitting node schedules all current nodes in parallel**,
subject to application quota. Include node to target one current branch, including a follow-up
from a specific panel. No worker starts if any selected binding is missing or unauthorized.
GET on the returned request ID lists every child. They can finish independently.
A new submission after a failed child should specify that node and a new key.

Routes default to no upstream material. Set allowMaterial to true only for authorized
recipients of the mapped body. To pass a Kumo result instead, replace materialField with
artifactField and configure the permitted source node on that route. The caller cannot
substitute another version. A redirect, invalid mapping or lookup failure rejects admission.
A replay returns the original accepted batch even if the upstream has moved on.

Run `python -B scripts/verify_lookup.py java -jar target/kumo.jar` to test both paths
against a local upstream. The Maven tests hold two workers open, queue a restart and
verify the pinned agent and environment despite a subsequent configuration change.

Use one trusted local process per data directory. Protect the submissions directory as
confidential. It contains plaintext inputs and outputs. A restart marks unfinished work
unconfirmed and never retries it automatically. Keep configuration IDs stable across restarts.
