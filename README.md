# Kram

Kram is a workflow and job orchestration engine with PostgreSQL durability,
graph execution, human and machine tasks, and replaceable infrastructure adapters.
The engine is implemented in Java 25; applications and workers in other languages
integrate through HTTPS/JSON APIs and broker events.

The engine decides what runs, when it runs, and whether it succeeded. JDBC, HTTP,
TLS/JWT, cron parsing, and broker clients live outside the engine.

## Implemented

| Capability | Behavior |
| --- | --- |
| Graph workflows | Parallel dependency DAGs; named outcomes; nested fork/join graphs inside loops; declared sink; configurable visit bound |
| Task adapters | Human inbox, machine handlers, and open task kinds through engine ports |
| Audit and evolution | Actor-attributed history; immutable revisions; suggested mappings and impact previews; keep existing instances on their revisions or migrate atomically across multiple versions |
| PostgreSQL | Transactional state, retry/lease recovery, schedules, workers, audit hash chains, and outbox |
| Scheduling | Background recovery, one-shot and timezone-aware UNIX cron schedules, durable catch-up |
| Distributed workers | Separate HTTPS workers, registration generations, task and membership heartbeats, bounded execution pools |
| Capacity | Workflow concurrency, cross-instance limits per worker and handler type, priority scheduling |
| Failure handling | Bounded exponential retries, timeout recovery, dead letters, cancellation, terminal-instance replay |
| Compensation | Persisted reverse-completion saga steps, including repeated loop visits; retryable compensation and visible failure states |
| Transport | Setu TCP/TLS and Kafka adapters; manual acknowledgment; transactional outbox with fenced delivery leases and retry |
| Security | HTTPS, optional mTLS bound to JWT subject, RS256 issuer/audience/time/scope checks, live key/token revocation inputs |
| Observability | Prometheus counters/duration summaries, queue/task/worker gauges, readiness/liveness endpoints |
| Operations | Certificate and token provisioning, container distribution, Compose overlays, Kubernetes manifests, CI and JMH |

PostgreSQL is the runtime database. The in-memory adapter remains available for
domain tests and the small local demo. Infrastructure dependencies are checked by
architecture tests.

## Build and test

Requires JDK 25, Maven 3.9+, and Python 3.10+ for certificate provisioning tests.

```powershell
mvn "-Pcoverage,stress" clean verify
python scripts/check-coverage.py
./scripts/run-demo.ps1 -SkipBuild
```

The suite starts isolated native PostgreSQL and Kafka processes on random local
ports. No database installation or Docker is needed for these tests. It also
checks PostgreSQL process restart, competing sessions/workers, cron recovery,
compensation, HTTPS/mTLS/JWT, and remote task execution. The Setu live test is
enabled when `KRAM_TEST_SETU_HOST` is set; Setu's Java 26 server is a separate
project/process. See [development and verification](docs/development.md).

## Run with PostgreSQL

Build the runtime distribution and provision local development credentials:

```powershell
mvn -pl kram-server -am -DskipTests package
python scripts/provision-dev.py
docker compose up --build -d
```

On Linux, export `KRAM_SECRETS_GID=$(id -g)` before Compose so the non-root
containers can read their mounted group-readable secrets. Provisioning writes
certificates, a private development CA, JWT signing keys, one-day operator/worker
tokens, and random passwords beneath ignored `.runtime/`. It never installs the
CA into system trust. Keep that directory private.

The base stack runs PostgreSQL, an HTTPS API, and a separate machine worker.
Durable database polling drives execution without a broker. To enable transport:

```powershell
# Setu's checked-out source defaults to ../Setu; override SETU_SOURCE if needed.
docker compose -f compose.yaml -f compose.setu.yaml up --build -d

# Or a single-node development Kafka broker.
docker compose -f compose.yaml -f compose.kafka.yaml up --build -d
```

The native runtime defaults to Setu. The base Compose stack explicitly selects
`none` to keep its dependencies self-contained. Both broker modes retain
PostgreSQL recovery polling, so a lost wakeup cannot strand durable work.

Submit a parallel loop example using the development operator token:

```powershell
$token = Get-Content -Raw .runtime/secrets/admin-token
curl.exe --cacert .runtime/certs/ca.crt -H "Authorization: Bearer $token" -H "Content-Type: application/json" --data-binary "@examples/parallel-loop.json" https://localhost:8443/workflows
```

The two machine branches run concurrently; a human claims the review node and
selects `again` or `approve`. [API and runtime instructions](docs/runtime.md)
describe human claims, worker identities, scheduling, security, rotation, metrics,
database recovery, native launch, and Kubernetes setup.

## Interactive API documentation

With the server running, open [Swagger UI](https://localhost:8443/swagger-ui/)
to browse the API and try requests. Select **Authorize** and paste a bearer JWT
without the `Bearer` prefix. The [checked-in OpenAPI YAML](kram-server/src/main/resources/openapi.yaml)
is also available from the running server at [`/openapi.yaml`](https://localhost:8443/openapi.yaml).
See [Swagger access and authentication](docs/runtime.md#swagger-ui) for TLS and local development setup.

## Administration workspace

The Rust/Leptos console authors dependency DAGs and routed workflows with named
outcomes, forks, joins, and bounded loops. It includes a definition catalog,
versioned shared drafts, reviewed revision publication and instance migration,
run/audit/worker monitoring, human task actions, and schedule management.
Publishing and starting a run are separate actions.

Build the runtime with `mvn -Pconsole -pl kram-server -am package` after installing
the [console toolchain](kram-console/README.md), then open `/console/` on the API
origin. Docker builds include the console. [Auth0 sign-in](docs/auth0.md) uses
Authorization Code + PKCE; browser access tokens stay in memory. Operator JWTs
remain available for development. See [console usage](kram-console/README.md)
and [workspace milestones](docs/admin-workspace.md).

The [desktop admin app](kram-desktop/README.md) uses the same console with native
environment profiles, OS credential storage, reviewed remote promotion, and a
bundled Java/PostgreSQL runtime for durable offline execution. Admins can author
and test locally, export configuration without credentials, and publish to a
selected remote server.

## Python application and event examples

The [Python order-processing example](examples/python/README.md) demonstrates an
application submitting an `order.placed` business event through the API, a Python
worker validating and pricing the order and writing a receipt, and a consumer
observing audit events. The application and worker use Python's standard library;
an optional Kafka consumer reacts to Kram's `workflow.changed` notifications.

```powershell
# With the API running and development credentials provisioned:
python examples/python/provision-worker.py
$order = python examples/python/submit.py | ConvertFrom-Json
python examples/python/worker.py --workflow $order.id
python examples/python/events.py --workflow $order.id
```

The Python worker has its own identity and handler types, so it can run alongside
the included Java worker. Broker notifications prompt consumers to read state or
claim work through the API; the engine still owns task execution and durability.
The example guide includes live observation, Kafka setup, and delivery semantics.

## Architecture

```text
HTTPS client / human inbox / local or remote worker
                         |
                  engine input ports
                         |
              application + domain policy
                         |
                  engine output ports
                         ^
                         |
      PostgreSQL / observer / schedule calculator adapters

Composition root: kram-server
Transport adapters: Setu and Kafka, behind broker-neutral contracts
```

The engine has no runtime library dependencies. Persistence implements
`WorkflowRepository` and `RuntimeRepository`, which are owned by the engine.
Broker clients never decide whether a task succeeded: all execution still claims,
starts, heartbeats, and reports through the engine.

Inbound adapters invoke engine input ports only. `RuntimeOperations` includes
`RuntimeQueries` and `AuthenticatedTaskOperations`: task ownership, worker
generation checks, membership-bounded leases, and completion receipts are engine
policy. HTTP handles authentication, scopes, request conversion, and response
mapping. Transport JSON is independent of persistence snapshots. Compiled-class
and Maven dependency tests enforce the layer and module boundaries, including
fully qualified references and generic signatures.

| Module | Responsibility |
| --- | --- |
| `kram-engine` | Graph state, leases, retries, capacity policy, compensation, version migration, schedules, worker membership, ports |
| `kram-api` | Local workflow/human adapters, public summaries and audit views |
| `kram-worker` | Handler/provider contracts, synchronous execution with optional automatic heartbeat, HTTP task client |
| `kram-persistence` | PostgreSQL JDBC/JSON adapter, schema migration, transactional audit/outbox; in-memory development adapter |
| `kram-security` | JWT verification/scopes, TLS contexts, development identity provisioning |
| `kram-broker` | Transport envelope, bounded codec, publish/subscribe/ack contracts |
| `kram-broker-setu` | Setu's external framed TCP/TLS protocol |
| `kram-broker-kafka` | Kafka producer and manual-commit consumer adapter |
| `kram-server` | HTTP/TLS server, scheduler lifecycle, outbox relay, metrics, configuration, standalone server/worker entry points |
| `kram-benchmark` | Forked JMH scheduling, claims, lease recovery, and workflow throughput |

## Execution and durability

Each claim acquires an expiring token. Stale attempts and migrated leases cannot
change state. A task's execution timeout is independent of lease renewal.
Retries retain the logical execution key; a loop revisit or explicit migration
reset gets a new key.

Every accepted command persists the new immutable snapshot, appended audit
events, and an outbox wakeup in one transaction. Definition publication locks the
definition family. Its default `MIGRATE_ALL` mode migrates every instance in that
transaction; `KEEP_EXISTING` releases the new revision while existing instances
keep running unchanged. Old instances can later migrate across multiple revisions
using saved mappings or an explicit direct plan. Previews show effects and blockers;
instance migrations check the reviewed target and concurrency version. Invalid
transitions roll back the whole operation. Terminal instances are never reopened.

Named graph routes can fork only with an explicit matching join. Token contexts
and join arrivals are persisted by fork visit, so nested branches and repeated
iterations cannot satisfy each other's joins. A sink completes only when all
branches have joined. `maxVisits` defaults to 10,000 and bounds accidental loops.
See [graph and migration semantics](docs/workflow-evolution.md).

Machine handlers can name a `compensationType`. Successful visits retain their
original task input and output in a compensation log. A permanent failure fences
remaining work and schedules compensation in reverse completion order. Compensation
uses ordinary claims, timeouts, retries, idempotency keys, and audit events.

## Operational guarantees

Kram provides at-least-once execution and delivery. Handlers must deduplicate
external effects using their execution idempotency key. Lease fencing cannot undo
an external write or forcibly stop arbitrary handler code; compensation is an
explicit business action.

Audit events are append-only through repository contracts and stored with a
verifiable hash chain. Database administrators remain trusted; the chain is not
an externally signed ledger. Counters describe the current server process,
while queue/task/worker gauges are read from durable state.

The included Compose/Kubernetes configurations are development starting points.
Database replication/backups, identity-provider administration, broker replication,
certificate issuance policy, and external-side-effect semantics belong to the
deployment and application using Kram. Container/Kubernetes artifacts require
their respective runtimes to validate in the target environment.

Further details: [architecture](docs/architecture.md), [runtime/API](docs/runtime.md),
[workflow evolution](docs/workflow-evolution.md), [development/CI/benchmarks](docs/development.md).

## Development follow-up

The capabilities above are implemented; this README does not define an unfinished
feature roadmap. CI enforces module coverage floors from combined runtime reports.
The dedicated Setu compatibility workflow builds a pinned Java 26 broker and checks
the Java 25 adapter in memory and file modes. Validation on target container and
Kubernetes runtimes remains deployment follow-up work.
See [development follow-up](docs/development.md#development-follow-up) for scope.
