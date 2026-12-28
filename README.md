# Kumo Agent Runtime

[简体中文](README.zh.md)

Kumo (くも) aims to let a business application submit an instruction for a requirement and a workflow step, then retrieve the result. A person can return to a draft after its worker has exited. The next agent gets the exact revision the person approved.

## Choose a demo

- **This branch (Go + React)** runs a fixed order-export workflow locally.
- **[Java 21 + Vue](https://github.com/core607/kumo-runtime/tree/java)** adds the [management console](https://github.com/core607/kumo-runtime/blob/java/docs/console.md) to the same example. Use that branch for sign-in, agent configuration, business integrations, sessions, tasks and audit history.

## Status

The [first local handoff](docs/demo.md) runs on loopback. Four short-lived processes use deterministic responses for an order export example. No credentials, model calls or cluster are required. See the [product scope](docs/product.md).

The demonstration covers four runs — drafting, answering a question, revising and designing.

## Open the example

Clone this branch:

```sh
git clone --branch main https://github.com/core607/kumo-runtime.git
cd kumo-runtime
```

Use `github.com/core607/kumo-runtime` as the Go module path. Update existing imports to match. The executable is still named `kumo`.

Use Go 1.27 and Node.js 24.19+ with npm. Build React 19 before compiling the Go server. Vite writes the production assets to `web/dist`. Go embeds them so the executable runs without Node.js.

```sh
npm --prefix web ci
npm --prefix web run build
go run ./cmd/kumo
```

Open [the review page](http://127.0.0.1:8787). Follow the six steps from the initial draft through the approved handoff. Expand the design input to compare it with v2. Refresh to resume or pass `--data` with a new directory to start over.

## Verify the repository

Run from the repository root with the build tools above, Git and Python 3.10+. On Windows use `bin/kumo.exe` for the build output and the verification command.

```sh
python scripts/check_repo.py
python scripts/test_pr_size.py
npm --prefix web ci
npm --prefix web test
npm --prefix web run build
go test ./...
go build -o bin/kumo ./cmd/kumo
python scripts/verify_handoff.py bin/kumo
```

The first command checks guidance, local links and skill pointers. The second exercises PR size limits in disposable Git repositories. The last command compares the served files with the Vite build and tests the server across a restart in a disposable directory.

[Product scope](docs/product.md) · [Architecture](docs/architecture.md) · [Decisions](notes/README.md) · [Contributing](AGENTS.md)

## License

Kumo's code and documentation are available under the [MIT License](LICENSE). Third-party components retain their own licenses.
