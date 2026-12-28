# Kumo Agent Runtime

[Submit and query independent business runs](docs/access.md) with application-scoped credentials and JVM or Python probes. With [node lookup](docs/access.md#resolve-current-nodes), omit `node` to run all current nodes in parallel within quota, or specify one.

[简体中文](README.zh.md)

Kumo (くも) aims to let a business application submit an instruction for a requirement and a workflow step, then retrieve the result. A person can return to a draft after its worker has exited. The next agent gets the exact revision the person approved.

## Status

The [first local handoff](docs/demo.md) runs on loopback. Four short-lived processes use deterministic responses for an order export example. No credentials, model calls or cluster are required. See the [product scope](docs/product.md).

The demonstration covers four runs — drafting, answering a question, revising and designing.

## Java comparison

This branch uses Java 21 and Vue 3. It shares the six-step interaction and verification script with [the Go and React implementation](https://github.com/core607/kumo-runtime/tree/main). Give each server its own data directory and port.

## Open the example

Clone this branch:

```sh
git clone --branch java https://github.com/core607/kumo-runtime.git
cd kumo-runtime
```

Install JDK 21 or later and Node.js 24.19+ with npm. Maven installs locked dependencies, builds the Vue page with Vite, runs the Java and component tests and packages the result. Node.js is only needed at build time.

Run `./mvnw clean verify` (in PowerShell use `.\mvnw.cmd clean verify`). Start `java -jar target/kumo.jar --port 8788` and open [the review page](http://127.0.0.1:8788). Follow the six steps from the initial draft through the approved handoff. Expand the design input to compare it with v2. Refresh to resume or use `--data .kumo-java-demo/second` on the next launch to start a fresh case.

Use a separate keypress for each decision. If a case changes at the same address, refresh and review it again. A failed question stays in history and still allows returning the draft. See [the Java request format and browser checks](docs/demo.md) before using a scripted client.

## Open the management console

Follow **管理后台** in the example or visit [the console](http://127.0.0.1:8788/admin/). Sign in as `admin`. First launch uses `KUMO_ADMIN_PASSWORD` or generates `.kumo-java-demo/admin-initial-password`. Keep it private and change the password after sign-in. The [console guide](docs/console.md) covers application access, Agent bindings, execution environments, tasks, sessions, roles, audit and same-origin embedding. The console and example share one JAR. File-only access mode disables both pages.

## Verify the repository

Run from the repository root with the build tools above, Git and Python 3.10+. The Maven wrapper downloads Maven on first use.

```sh
python scripts/check_repo.py
python scripts/test_pr_size.py
./mvnw clean verify
python scripts/verify_handoff.py java -jar target/kumo.jar
```

The first command checks guidance, local links and skill pointers. The second exercises PR size limits in disposable Git repositories. The last command compares the served files with the Vite build and tests the server across a restart in a disposable directory.

[Product scope](docs/product.md) · [Architecture](docs/architecture.md) · [Decisions](notes/README.md) · [Contributing](AGENTS.md)

## License

Kumo's code and documentation are available under the [MIT License](LICENSE). Third-party components retain their own licenses.
