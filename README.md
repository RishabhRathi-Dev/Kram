# Kram

![Kram — durable workflow orchestration. Design, publish, and run.](docs/media/github-social-preview.jpg)

Kram is a workflow and job orchestration engine for durable business processes.
It coordinates machine handlers and human tasks, persists execution in
PostgreSQL, and supports parallel workflows, bounded loops, retries,
compensation, and revision migration.

The engine runs on Java 25. Applications and workers can use any language that
supports HTTPS and JSON. A Rust browser console and desktop application provide
workflow authoring, release review, and runtime administration.

## See Kram in action

![Animated console demo: validate, publish, start a run, inspect completed tasks, and load audit history](docs/media/publish-run-inspect.gif)

Design a workflow on the canvas, publish a revision, then start and inspect a run.
**[Watch the MP4 demo](docs/media/publish-run-inspect.mp4)** ·
[Static screenshots and guided tour](docs/visual-tour.md) ·
[Try it locally](#quick-start)

The 16-second recording uses the real console, PostgreSQL, and a local worker.
It includes reading pauses and is not a benchmark.

<details>
<summary>View the workflow designer screenshot</summary>

![Kram console showing a four-task diamond workflow and the selected task's properties](docs/media/workflow-designer.png)

</details>

## From draft to execution

```mermaid
flowchart LR
    draft["Draft"] --> validate["Validate"]
    validate --> publish["Publish"]
    publish -->|"Explicit action"| run["Run"]
    run --> tasks["Tasks"]
    tasks --> inspect["State + audit"]
```

Publishing creates an immutable definition. **Run** is a separate action; each
instance tracks its task state and audit history. The
[workflow guide](docs/workflow-evolution.md#graph-execution) includes Mermaid
diagrams for parallel dependencies and human-review loops.

## How the pieces fit

![Architecture overview: consoles and workers use the API, the Java engine persists state and audit in PostgreSQL, and optional brokers carry wakeups](docs/media/architecture-overview.svg)

The engine owns task state and execution policy. Workers claim and report work
through the API. PostgreSQL stores durable state; optional brokers deliver
wakeups. See the [architecture guide](docs/architecture.md) for ports,
transactions, and recovery guarantees.

## Documentation

| Guide | Contents |
| --- | --- |
| [Visual tour](docs/visual-tour.md) | Console screenshots and a recorded publish → run → inspect walkthrough |
| [Runtime and API](docs/runtime.md) | Deployment, environment variables, HTTP endpoints, workers, scheduling, security, and operations |
| [Workflow execution and evolution](docs/workflow-evolution.md) | Dependency graphs, routed loops, actors, audit history, immutable revisions, and migration plans |
| [Browser console](kram-console/README.md) | Console setup, shared drafts, workflow publication, human tasks, and monitoring |
| [Desktop administration](kram-desktop/README.md) | Native profiles, offline execution, promotion, backup and restore, packaging, and releases |
| [Auth0 sign-in](docs/auth0.md) | Tenant setup, browser and native clients, permissions, sessions, and key rotation |
| [Architecture](docs/architecture.md) | Module boundaries, engine ports, persistence transactions, leases, and messaging |
| [Development](docs/development.md) | Toolchains, tests, coverage, CI, Setu compatibility, and benchmarks |
| [Python integration](examples/python/README.md) | A complete application, worker, audit observer, and optional Kafka consumer |
| [OpenAPI contract](kram-server/src/main/resources/openapi.yaml) | Request and response schemas for the HTTP API |

## Capabilities

| Area | Supported behavior |
| --- | --- |
| Workflow execution | Dependency DAGs, named outcomes, nested fork/join graphs, bounded loops, human tasks, and custom task kinds |
| Reliability | Optional idempotent submission, durable leases, worker heartbeats, timeout recovery, bounded exponential retries, dead letters, cancellation, and terminal-instance replay |
| Compensation | Persisted saga steps in reverse completion order, including repeated loop visits and retryable compensation tasks |
| Versioning | Immutable definition revisions, shared drafts, impact previews, publication with or without immediate migration, and migration across multiple revisions |
| Scheduling and capacity | One-shot and timezone-aware UNIX cron schedules, durable catch-up, workflow concurrency, per-worker and handler-type limits, and task priorities |
| Integration | HTTPS/JSON APIs, Java handler providers, Setu and Kafka adapters, transactional outbox delivery, and broker-independent recovery polling |
| Security and audit | HTTPS, optional mTLS, scoped RS256 JWTs, Auth0 PKCE sign-in, revocation inputs, and actor-attributed audit hash chains |
| Administration | Browser and desktop consoles, local offline execution, Prometheus metrics, health endpoints, Compose, and Kubernetes manifests |

## Quick start

Run the commands below from the repository root. PowerShell examples use
`curl.exe` to avoid the `curl` alias in Windows PowerShell.

### Prerequisites

| Tool | Required for |
| --- | --- |
| JDK 25, including `java` and `keytool` on `PATH` | Building the engine and provisioning development credentials |
| Maven 3.9+ | Java builds and tests |
| Python 3.10+ | Development provisioning and repository tooling |
| Docker with Compose | The container-based runtime below |
| Rust and Trunk | Building the console locally; Docker builds install these in their build stage |

For the pinned browser toolchain, see the [console build instructions](kram-console/README.md#build-and-verify).
Desktop packaging has additional [platform prerequisites](kram-desktop/README.md).

### Run the local engine demo

For a first look without a database or broker, run:

```powershell
./scripts/run-demo.ps1
```

The script compiles the required modules and executes a four-task dependency
graph using the in-memory repository. It prints task execution and a completed
workflow summary. This demo has no HTTP server and does not retain state after exit.

### Watch the console walkthrough

The [recorded end-to-end demo](docs/media/publish-run-inspect.gif) shows validation,
publication, a separate **Run** action, completed tasks, and audit history in the
browser console. See the [visual tour](docs/visual-tour.md) for still images and a
step-by-step description.

### Start the durable runtime

Build the Java distribution, provision development credentials, and start the
Compose stack:

```powershell
mvn -pl kram-server -am -DskipTests package
python scripts/provision-dev.py
docker compose up --build -d
docker compose ps
```

On Linux, run `export KRAM_SECRETS_GID=$(id -g)` before the Compose command so
the non-root containers can read their mounted group-readable secrets.

Provisioning creates certificates, a private development CA, signing keys,
one-day operator and worker tokens, and random passwords beneath the ignored
`.runtime/` directory. It refuses to overwrite an existing directory; skip this
step if valid credentials are already provisioned. Keep the directory private.
The script does not add its CA to system trust.

The stack starts PostgreSQL, an HTTPS API with the browser console, and a
separate Java machine worker. Wait for the server to become healthy before
submitting work. The API is exposed at `https://localhost:8443`; PostgreSQL data
is retained in the `postgres-data` volume.

### Submit and inspect a workflow

Submit the [diamond example](examples/diamond.json), which uses the Java
worker's built-in `echo` handler:

```powershell
$token = (Get-Content -Raw .runtime/secrets/admin-token).Trim()
$key = [guid]::NewGuid().ToString()
$submitted = curl.exe --fail-with-body --cacert .runtime/certs/ca.crt -H "Authorization: Bearer $token" -H "Idempotency-Key: $key" -H "Content-Type: application/json" --data-binary "@examples/diamond.json" https://localhost:8443/workflows | ConvertFrom-Json
$workflowId = $submitted.id
curl.exe --fail-with-body --cacert .runtime/certs/ca.crt -H "Authorization: Bearer $token" "https://localhost:8443/workflows/$workflowId"
```

The worker runs `validate`, then makes `a` and `b` eligible in parallel, and
finishes with `finish`. Repeat the final GET to observe the terminal
`COMPLETED` status. If the submission response is lost, repeat the POST with the
same `$key`, identity, and definition to recover the run. Generate a new key for
each intended run. Omitting the header creates a new instance on every successful
POST. See [retrying submissions](docs/runtime.md#retrying-workflow-submissions).

The [parallel-loop example](examples/parallel-loop.json) adds a human review
with `again` and `approve` outcomes. The [saga example](examples/saga.json)
demonstrates compensation. See the [runtime guide](docs/runtime.md#http-api)
for human claims, task actions, and API permissions.

### Open the administration tools

Open the [browser console](https://localhost:8443/console/) to author definitions,
manage drafts, review revisions, and inspect runs. Use the provisioned operator
JWT for local development, or configure [Auth0](docs/auth0.md) for operator
sign-in. Browser access tokens stay in memory. Publishing a definition and
starting an instance are separate actions in the console.

The [Swagger UI](https://localhost:8443/swagger-ui/) provides interactive API
documentation. Select **Authorize** and paste a bearer JWT without the `Bearer`
prefix. The contract is also served at
[`/openapi.yaml`](https://localhost:8443/openapi.yaml).
Browser access requires trusting the server certificate; follow the
[local TLS instructions](docs/runtime.md#swagger-ui).

The [desktop application](kram-desktop/README.md) uses the same console with
native environment profiles, OS credential storage, and a bundled
Java/PostgreSQL runtime. It supports local execution, encrypted backups, and
reviewed publication to a selected remote server.

### Stop or troubleshoot the stack

```powershell
docker compose logs --tail=100 server worker
docker compose down
```

Stopping the stack retains database data. Removing its volume deletes that
data. If requests fail after a day, check the development token expiry and use
the [credential rotation instructions](docs/runtime.md#security-provisioning-rotation-and-revocation).

## Broker integration

The base Compose stack sets `KRAM_BROKER=none` and uses durable polling. To add
one of the supported brokers, use its overlay:

```powershell
# Setu source defaults to ../Setu; set SETU_SOURCE for a different checkout.
docker compose -f compose.yaml -f compose.setu.yaml up --build -d

# Alternatively, start the development Kafka broker.
docker compose -f compose.yaml -f compose.kafka.yaml up --build -d
```

The native runtime defaults to Setu; explicitly select `none` for a native
deployment without a broker. Both broker adapters retain PostgreSQL-backed
recovery polling. Notifications prompt workers to read state and claim work
through the API; the engine controls task ownership and completion.
See [broker operation](docs/runtime.md#broker-operation) for transport settings
and delivery behavior.

## Integrate an application or worker

The [Python order-processing example](examples/python/README.md) demonstrates
submitting a business event, running Python task handlers, and observing audit
events. With the development API running, execute:

```powershell
python examples/python/provision-worker.py
$order = python examples/python/submit.py | ConvertFrom-Json
python examples/python/worker.py --workflow $order.id
python examples/python/events.py --workflow $order.id
```

The Python worker has its own identity and handler types and can run alongside
the Java worker. The example uses the Python standard library, with an optional
Kafka consumer dependency. Its guide explains submission semantics, task
idempotency, live observation, and receipt storage.

Java workers can install handlers through `TaskHandlerProvider`. Other language
workers implement the register, claim, start, heartbeat, and complete/fail
protocol documented in the [HTTP API](docs/runtime.md#http-api).

## Architecture and execution guarantees

The engine owns workflow state and execution policy. HTTP, PostgreSQL, TLS/JWT,
cron parsing, and broker clients are adapters around engine-owned ports.
The engine has no runtime library dependencies. Compiled-class and Maven
dependency tests enforce these boundaries.

| Module | Responsibility |
| --- | --- |
| `kram-engine` | Graph state, leases, retries, capacity, compensation, migration, schedules, membership, and ports |
| `kram-api` | Local workflow and human-task adapters, summaries, and audit views |
| `kram-worker` | Handler contracts, local execution, automatic heartbeats, and HTTP task client |
| `kram-persistence` | PostgreSQL schema migrations, transactional snapshots, audit and outbox; in-memory adapter |
| `kram-security` | JWT verification, scopes, TLS contexts, and development identity tooling |
| `kram-broker` | Transport envelope, codec, publication, subscription, and acknowledgment contracts |
| `kram-broker-setu`, `kram-broker-kafka` | Setu and Kafka transport implementations |
| `kram-server` | Composition roots, HTTP API, recovery lifecycle, outbox relay, metrics, and scheduling |
| `kram-benchmark` | JMH measurements of scheduling, claims, recovery, and throughput |
| `kram-console`, `kram-desktop` | Browser administration and native runtime/profile management |

Accepted instance changes persist state, audit events, and outbox intent in one
transaction. Expiring lease tokens fence stale attempts. Execution timeouts
remain independent of lease renewal. Revision publication can keep existing
instances on their definitions or migrate the family atomically; individual
migration checks the reviewed target revision and instance version.

Kram provides **at-least-once execution and delivery**. Handlers must deduplicate
external effects using their execution idempotency key. Lease fencing cannot
undo an external write or forcibly stop handler code. Compensation is an explicit
business operation. Audit hash chains detect inconsistency, but database
administrators remain trusted.

The [architecture guide](docs/architecture.md) explains persistence and adapter
boundaries. The [workflow guide](docs/workflow-evolution.md) defines graph,
revision, and migration semantics.

## Development and verification

Run Java unit and integration tests with coverage, including stress scenarios:

```powershell
mvn "-Pcoverage,stress" clean verify
python scripts/check-coverage.py
```

Integration fixtures start isolated PostgreSQL and Kafka processes on
local ports; those tests do not require a database installation or Docker.
The live Setu test requires a separately configured broker. Console, desktop,
Python tooling, and benchmark checks are described in the
[development guide](docs/development.md).

Compose and Kubernetes manifests are deployment starting points. Configure
database backups, certificate issuance, identity-provider permissions, broker
availability, and application idempotency for the target environment. Container
and installer behavior should be validated on the platforms used for deployment.
