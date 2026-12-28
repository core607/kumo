# Management console

Build the [Java branch](../README.md#open-the-example), then run `java -jar target/kumo.jar --port 8788` from the checkout. Leave `KUMO_ACCESS_FILE` unset. The public order example lives at `/`; the console lives at [http://127.0.0.1:8788/admin/](http://127.0.0.1:8788/admin/).

## First sign-in

Use `admin`. Supply `KUMO_ADMIN_PASSWORD` through the environment **before first initialization**, or read the generated password locally from `admin-initial-password` inside the data directory (default `.kumo-java-demo`). Change it in the account menu. A restart does not reset a saved password. Protect this directory: it also contains application data, audit history and local keys. Never commit it. Use a fresh directory for a trial and back up existing data before upgrading.

1. Start a draft in the order example. Follow **管理后台** and sign in. In **运行概览**, open the recent task. Compare the output with the original document. **会话管理** groups related runs; the task detail shows the specific attempt.
2. Under **角色管理** create a role with only Agent viewing rights. In **用户管理** add a user with that role. Open another browser profile to verify read-only access. Disable the user and refresh the second browser. Check **操作审计** for the change.
3. **Agent 管理** controls versions, instructions, model and tool grants. **接入系统** issues a separate application key. Register a trusted directory and optional detail endpoint; allocate capacity to the application in **执行环境**, then choose an Agent and environment in **节点绑定**. The initial local capacity belongs to the built-in example. Reduce its allocation before assigning slots elsewhere.

## Access boundaries

The local example is **not** protected by a console login. Use a trusted workstation and keep the default loopback binding. Admin sessions apply to `/api/kumo` only. Business clients use a Bearer key with `POST /api/access/runs` and `GET /api/access/runs/{runId}`. See [the local caller fixture](../scripts/verify_managed.py) for exact directory, detail, idempotency, key rotation and revocation examples. Setting [file access](access.md) instead starts an API-only service without the UI.

A trusted host on the same origin can mount the same authenticated console:

```js
import { mount } from "/console.js";
const dispose = mount(document.querySelector("#console"), { base: "/" });
// Call dispose() before removing the host element.
```

Serve the module, its stylesheet and API under the same base path. Use a trailing slash. The host owns routing; embedding never transfers its privileges to Kumo.

## Optional execution

The default example uses a disposable JVM. For the Python probe, start the JAR from the checkout with `--provider python-probe --python python3`. For SDK execution use an isolated Python environment with [the pinned dependency](../worker/requirements-sdk.txt), select its interpreter with `--python`, then configure a trusted model. Testing a configured model can send a live request and incur charges. Limit model, tool and cluster configuration to trusted administrators.

The [Worker image](../worker/Dockerfile) builds with `worker/` as context. Job execution needs a reachable Kubernetes API, kubectl, suitable namespace permissions and a pullable image. For shared MySQL storage configure `KUMO_JDBC_URL`, `KUMO_MYSQL_USER`, `KUMO_MYSQL_PASSWORD`, a shared Base64-encoded 32-byte random `KUMO_CREDENTIAL_KEY` and an initial admin password. Use a dedicated database: migrations run automatically unless `KUMO_MIGRATION_MODE=validate`. No cluster or database is needed for the local checks.

## Verify

From the repository root after building, run:

```sh
python3 scripts/verify_managed.py java -jar target/kumo.jar
python3 scripts/verify_roles.py java -jar target/kumo.jar
python3 scripts/verify_people.py java -jar target/kumo.jar
```

The access suite in `verify_access.py` also runs the first two checks and the Python Worker tests. The browser suite in `verify_review.py` includes the last one. The last check requires Playwright and Chrome. These use disposable local data and synthetic clients. They do not certify a live model, a database migration or an external cluster.
