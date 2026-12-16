# Architecture

Kram separates workflow policy from infrastructure through engine-owned input and
output ports. The engine's domain imports only JDK types, and its Maven module has
no runtime library dependencies. HTTP, persistence, identity, scheduling, and
messaging adapters implement the surrounding system.

This guide describes the boundaries contributors must preserve and the state
transitions operators rely on. See the [runtime guide](runtime.md) for deployment
and API details and [workflow evolution](workflow-evolution.md) for graph and
migration rules.

## Contents

- [Component boundaries](#component-boundaries)
- [Aggregate and graph state](#aggregate-and-graph-state)
- [Leases, retries, and execution limits](#leases-retries-and-execution-limits)
- [PostgreSQL adapter](#postgresql-adapter)
- [Schedules and recovery](#schedules-and-recovery)
- [Messaging](#messaging)
- [Security and lifecycle](#security-and-lifecycle)
- [Compensation and observability](#compensation-and-observability)

## Component boundaries

```mermaid
flowchart TB
    console["Browser console / desktop app"] --> http["HTTP API"]
    remote["Remote workers / HttpTaskClient"] --> http
    local["WorkflowApi / HumanTaskApi / LocalWorker"] --> inputs
    http --> inputs
    host["RuntimeHost: recovery timer"] --> inputs

    subgraph engine["kram-engine · JDK only"]
        inputs["Input ports<br/>WorkflowOperations / TaskOperations<br/>RuntimeOperations / RuntimeQueries / AuthenticatedTaskOperations"]
        services["WorkflowService / RuntimeService"]
        domain["Workflow / GraphRuntime<br/>Migration and capacity policy"]
        outputs["Output ports<br/>WorkflowRepository / RuntimeRepository<br/>WorkflowObserver / ScheduleCalculator"]
        inputs -. implemented by .-> services
        services --> domain
        services --> outputs
    end

    outputs -. implemented by .-> storage["PostgreSQL / in-memory repository"]
    outputs -. implemented by .-> metrics["PrometheusMetrics"]
    outputs -. implemented by .-> cron["CronScheduleCalculator"]
```

Solid arrows show calls or policy use; dotted arrows identify implementations of
engine-owned ports. The database adapter commits workflow state, audit history,
and outbox intent together. `OutboxDispatcher` publishes durable wakeups through
`MessagePublisher`, implemented by Setu and Kafka adapters. Workers still claim
tasks through the engine API; notifications do not grant task ownership.
`KramServerMain`, `KramWorkerMain`, and `KramOfflineMain` wire concrete components.

The engine never imports JDBC, JSON, Kafka, Setu, HTTP, TLS, JWT, or framework
classes. Filesystem, network, SQL, and executor dependencies are also forbidden in
the engine. Domain types cannot depend on application services or ports; input
and output ports cannot depend on each other or concrete services.

Inbound HTTP, local API, and worker adapters depend on input ports and domain
contracts. They cannot reach repositories or concrete application services.
Runtime queries (active and terminal workflows, live workers, schedules, readiness)
pass through `RuntimeQueries`. `AuthenticatedTaskOperations` owns task identity/lease checks,
membership fencing, heartbeat bounds, and idempotent completion checks. A claim
and its completion receipt bind both actor kind and ID. `RuntimeOperations` groups
these runtime contracts with registration and scheduling commands.

Only the server, worker, offline, and demo composition roots construct concrete services and
persistence adapters. Outbox and metrics adapters use engine output ports. JDBC
and snapshot JSON belong to persistence; HTTP and broker payloads use a separate
transport JSON codec. `RepositoryException` is an engine-owned failure contract, so
HTTP can map storage unavailability without importing a database adapter.
Authentication, scopes, TLS, networking, and HTTP status mapping remain adapter
responsibilities.

The browser console and Tauri desktop app share the Rust/Leptos interface. They
submit commands and display server state through the HTTP API. The desktop native
layer manages environment profiles, OS credentials, and bundled Java/PostgreSQL
processes; offline execution uses the same engine and persistence rules as a
remote server.

`ArchitectureTest` inspects compiled dependencies and Maven declarations. It
checks fully qualified references, field descriptors, and generic signatures as
well as imports. These checks enforce the boundaries above without adding a
runtime framework.

## Aggregate and graph state

Workflow instances hold an immutable definition revision, current task visits,
their instance concurrency version, an append-only audit prefix, graph token
contexts/join arrivals, and historical compensation entries.

Published definitions, editable drafts, and running instances have separate
lifecycles. `WorkflowDraft` stores an editable definition and editor metadata as
opaque JSON with its own optimistic version. Saving a draft can preserve an
incomplete definition and creates no run or dispatch event. Read-only HTTP
validation constructs the domain definition and reports field-level diagnostics;
publication uses the workflow input port before that definition becomes executable.

Dependency DAGs schedule after all prerequisites succeed. Routed graphs select
outgoing edges by named outcome. Parallel destinations require a declared join.
Each branch carries a stack of fork-visit frames. Arrivals are recorded under the
fork visit ID; a join activates only after all expected branches arrive. Nested
forks and loops therefore keep their synchronization state separate. Concurrent
visits to an undeclared shared node are rejected rather than merging tokens.

A sink cannot complete while tokens or join waits remain. Unvisited branches
become `SKIPPED`. The configurable `maxVisits` guard bounds loops.

## Leases, retries, and execution limits

Claims create a fresh lease token and increment attempts. Start, heartbeat,
completion, and failure validate the token and expiry. Execution timeout starts
at start and is not extended by heartbeats. Recovery consumes an expired attempt,
applies bounded backoff, and eventually records a dead letter.

Instance concurrency is domain policy. Cross-instance worker/type limits are
represented by `ExecutionLimits` and evaluated inside the repository's claim
transaction. PostgreSQL capacity-increasing claims share a transaction advisory
lock, preventing two independent sessions from both taking the last slot.
If a handler type is full, the worker can still claim the highest-priority
ready task of another supported type. Each attempt rechecks capacity under the
same locking rules. The claim returns no work if the worker is at its limit or
no eligible task has capacity. Optimistic version conflicts retry up to a
bounded limit.

Workers register capabilities and an expiring generation. Re-registration fences
older generations. HTTP commands bind registration, lease ownership, and JWT
subject. Machine leases cannot be extended beyond current membership expiry.
Worker death is recovered through durable task lease expiry.

## PostgreSQL adapter

`PostgresWorkflowRepository` accepts a `DataSource` and implements engine-owned
repository ports. Startup applies a serialized, versioned, checksum-verified SQL
migration. All SQL uses bound parameters for application data.

The database stores:

| Table | Contents |
| --- | --- |
| `kram_definitions` | Current immutable definition per name |
| `kram_definition_revisions` | Every revision, migration plan, author, timestamp |
| `kram_drafts` | Editable definition/editor JSON, independent version, author, timestamp |
| `kram_workflows` | Queryable name/revision/version/status plus complete JSON snapshot |
| `kram_submissions` | Actor and idempotency key mapped to a workflow ID and its original revision |
| `kram_workflow_events` | Appended actor-attributed events and hash-chain material |
| `kram_outbox` | Durable wakeups with lease token, expiry, attempts, retry time, last error |
| `kram_workers` | Capabilities, generation, heartbeat expiry |
| `kram_schedules` | One-shot/cron next firing, enabled state, optimistic version |
| `kram_schema_versions` | Applied SQL migration checksums |

The migration loader serializes startup upgrades and verifies previously applied
checksums before applying new migrations. `V2__workflow_drafts.sql` adds drafts.
`V3__workflow_submissions.sql` adds keyed submissions. Each upgrade leaves the
checksums of earlier migrations intact.

For a keyed submission, the transaction reserves a unique actor and key before
inserting the workflow. A deferred foreign key checks that the run exists at
commit. A concurrent retry waits for that transaction and can take the key if
it rolls back. After a commit, retries compare the request against the original
immutable revision and return the current run without writing audit or outbox
events.

Ordinary changes lock the definition family and compare the instance version.
Initial definition-only registration uses the same family lock as submission,
atomically storing current definition and attributable history with no instance
or outbox entry. Revision publication uses this lock too. `MIGRATE_ALL` validates the complete route
from each instance's revision and commits catalog, history, instances, audit, and
outbox together. `KEEP_EXISTING` updates only the catalog/history. Concurrent new
submissions cannot insert a stale revision; existing instances continue executing
their own immutable definitions. Instance migration checks its expected concurrency
version under that lock and applies saved revision mappings or a direct plan to an
explicit published target. Intermediate transformations never execute tasks or
complete live workflows early. Only the final snapshot is committed; no other
process sees partial migration.

Audit events and outbox intent are appended in the same transaction as state.
Audit verification checks sequence, canonical event data, hash links, and the
snapshot's complete audit prefix, including missing-tail detection. The adapter
does not expose audit-edit operations. Database administrators remain trusted.

The in-memory adapter implements the same boundaries with a monitor, including
capacity, outbox leases, schedules, and worker generation checks. It is used for
fast domain/runtime tests and the small demonstration, not by KramServerMain.

## Schedules and recovery

RuntimeService evaluates due schedules using an injected ScheduleCalculator.
Firing inserts a deterministically identified workflow and advances/disables the
schedule in one transaction. Two coordinators cannot create two firings for the
same schedule version. Cron calculations use an IANA timezone; missed firings are
caught up in bounded passes. New firings use the latest definition revision.

RuntimeHost periodically drives due schedules and scans active instances with a
keyset cursor to recover leases, retries, compensation, and ready work. Its
timers catch failures and retry later. No recovery state lives only in the timer.

## Messaging

MessagePublisher/MessageSubscriber are transport contracts, outside orchestration.
Setu uses the public framed TCP protocol so Kram remains Java 25 compatible while
Setu can run Java 26 independently. TLS sockets verify the broker hostname.
Kafka uses its client with idempotent, all-acks publication and explicit offset
commits; a nack seeks back to the record and prevents later same-partition commits.

OutboxDispatcher leases durable wakeups, publishes, and conditionally acknowledges
the lease. Broker acceptance followed by a crash can redeliver the same event ID.
Publication failure records a retry with bounded backoff. Wakeups contain workflow
identity/version, never task lease credentials.

A worker offers each notification to a bounded queue and acknowledges it even
if the queue is full. It claims work through the authenticated engine API.
Periodic scans give each run in a page one opportunity before filling spare
capacity with parallel claims. When the queue fills, the next scan resumes
after the last accepted run so later runs still get a turn.

## Security and lifecycle

`KramHttpServer` delegates RS256 access-token verification to `JwtAuthenticator`.
Issuer, audience, expiry, issue/not-before times, revocation identity, signature,
actor kind, and scopes are checked. Local tokens require a `jti`; Auth0 tokens
without one use a digest of the token as their revocation identity. Optional mTLS
requires the client certificate DNS/URI SAN to match the JWT subject. Public
workflow summaries exclude audit content and lease tokens; audit pages require
`audit:read`.

In local identity mode, file-based signing keys and token revocations are read
again for verification. Auth0 mode retrieves issuer-specific JWKS over HTTPS and
caches them for up to five minutes; see [operator sign-in](auth0.md) for refresh
and revocation behavior. TLS stores are reloaded for new handshakes. HTTP responses
close the connection so subsequent requests perform a new handshake. Leaf
certificates can be replaced under the same trusted CA; removing a CA from the
truststore revokes that trust anchor for new handshakes.

HTTP/plaintext development is loopback-only. PostgreSQL credentials, private keys,
broker authentication, and token files are supplied at the composition root.
Production certificate/identity issuance remains the deployment's responsibility.

## Compensation and observability

A task can specify `compensationType`. Each successful visit appends immutable
input/output material to the compensation log. Permanent failure cancels other
execution and creates compensation tasks in reverse completion order. Those tasks
use the same leases, retries, deadlines and audit. Final status is `COMPENSATED` or
`COMPENSATION_FAILED`; terminal replay creates a new instance with explicit lineage.

`WorkflowObserver` emits process-local counters and duration summaries after a
successful persistence operation; observer failure never changes persisted results.
`PrometheusMetrics` also reads durable queue, active-task, workflow and worker gauges.
`OutboxDispatcher` records broker publication failures and duration. Readiness checks
the database, and liveness reports the HTTP process.
