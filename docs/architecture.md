# Hexagonal architecture

The engine owns domain policy, driving ports, and persistence/observation ports.
Its domain imports only JDK types. Its POM has no runtime dependencies.
Architecture tests inspect compiled dependencies and Maven module declarations;
fully qualified references, field descriptors, and generic signatures are checked.

```text
HumanTaskApi / WorkflowApi / HTTPS / LocalWorker / HttpTaskClient
                                 |
          WorkflowOperations / TaskOperations / RuntimeOperations
                     RuntimeQueries / AuthenticatedTaskOperations
                                 |
                  WorkflowService / RuntimeService
                                 |
              Workflow / GraphRuntime / migration / capacity policy
                                 |
           WorkflowRepository / RuntimeRepository / WorkflowObserver
                                 ^
                                 |
             PostgreSQL / memory / Prometheus adapters

RuntimeHost drives recovery on a timer.
CronScheduleCalculator adapts cron-utils to ScheduleCalculator.
OutboxDispatcher adapts durable DispatchEvent to MessagePublisher.
SetuBroker and KafkaBroker implement broker-neutral transport contracts.
KramServerMain and KramWorkerMain construct and manage concrete components.
```

The engine never imports JDBC, JSON, Kafka, Setu, HTTP, TLS, JWT, or framework
classes. Filesystem, network, SQL, and executor dependencies are also forbidden in
the engine. Domain types cannot depend on application services or ports; input
and output ports cannot depend on each other or concrete services.

Inbound HTTP, local API, and worker adapters depend on input ports and domain
contracts. They cannot reach repositories or concrete application services.
Runtime queries (active workflows, live workers, schedules, readiness) pass through
RuntimeQueries. AuthenticatedTaskOperations owns task identity/lease checks,
membership fencing, heartbeat bounds, and idempotent completion checks. A claim
and its completion receipt bind both actor kind and ID. RuntimeOperations groups
these runtime contracts with registration and scheduling commands.

Only the server/demo composition roots construct concrete engine services and
persistence adapters. Outbox and metrics adapters use engine output ports. JDBC
and snapshot JSON belong to persistence; HTTP and broker payloads use a separate
transport JSON codec. RepositoryException is an engine-owned failure contract, so
HTTP can map storage unavailability without importing a database adapter.
Authentication, scopes, TLS, networking, and HTTP status mapping remain adapter
responsibilities.

## Aggregate and graph state

Workflow instances hold an immutable definition revision, current task visits,
their instance concurrency version, an append-only audit prefix, graph token
contexts/join arrivals, and historical compensation entries.

Dependency DAGs schedule after all prerequisites succeed. Routed graphs select
outgoing edges by named outcome. Parallel destinations require a declared join.
Each branch carries a stack of fork-visit frames. Arrivals are recorded under the
fork visit ID; a join activates only after all expected branches arrive. Nested
forks and loops therefore keep their synchronization state separate. Concurrent
visits to an undeclared shared node are rejected rather than merging tokens.

A sink cannot complete while tokens or join waits remain. Unvisited branches
become SKIPPED. The configurable maxVisits guard bounds loops.

## Leases, retries, and execution limits

Claims create a fresh lease token and increment attempts. Start, heartbeat,
completion, and failure validate the token and expiry. Execution timeout starts
at start and is not extended by heartbeats. Recovery consumes an expired attempt,
applies bounded backoff, and eventually records a dead letter.

Instance concurrency is domain policy. Cross-instance worker/type limits are
represented by ExecutionLimits and evaluated inside the repository's claim
transaction. PostgreSQL capacity-increasing claims share a transaction advisory
lock, preventing two independent sessions from both taking the last slot.
Capacity exhaustion is ordinary no-work; optimistic version conflicts retry up
to a bounded limit.

Workers register capabilities and an expiring generation. Re-registration fences
older generations. HTTP commands bind registration, lease ownership, and JWT
subject. Machine leases cannot be extended beyond current membership expiry.
Worker death is recovered through durable task lease expiry.

## PostgreSQL adapter

PostgresWorkflowRepository accepts a DataSource and implements engine-owned
repository ports. Startup applies a serialized, versioned, checksum-verified SQL
migration. All SQL uses bound parameters for application data.

The database stores:

| Table | Contents |
| --- | --- |
| kram_definitions | Current immutable definition per name |
| kram_definition_revisions | Every revision, migration plan, author, timestamp |
| kram_workflows | Queryable name/revision/version/status plus complete JSON snapshot |
| kram_workflow_events | Appended actor-attributed events and hash-chain material |
| kram_outbox | Durable wakeups with lease token, expiry, attempts, retry time, last error |
| kram_workers | Capabilities, generation, heartbeat expiry |
| kram_schedules | One-shot/cron next firing, enabled state, optimistic version |
| kram_schema_versions | Applied SQL migration checksums |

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

A worker acknowledges a notification after scheduling a task pass. It still
claims through the authenticated engine API. A bounded worker queue and periodic
database-backed scan make lost/duplicated notifications harmless. Broker
acknowledgment is independent of task completion.

## Security and lifecycle

KramHttpServer authenticates fixed-algorithm RS256 access tokens against explicit
JWKs. Issuer, audience, expiry, issue/not-before times, token ID, signature,
actor kind, and scopes are checked. mTLS optionally requires the client
certificate DNS/URI SAN to match the JWT subject. Public summaries exclude audit
content and tokens; audit pages require audit:read.

Keys, token revocation files, and TLS stores are reloaded for new verification/
handshake operations. HTTP responses close the connection so new requests get a
new handshake. Removing a signing key or revoking a token ID takes effect without
restarting the service. Leaf certificates can be replaced under the same trusted
CA; removing a CA from the truststore revokes that trust anchor for new handshakes.

HTTP/plaintext development is loopback-only. PostgreSQL credentials, private keys,
broker authentication, and token files are supplied at the composition root.
Production certificate/identity issuance remains the deployment's responsibility.

## Compensation and observability

A task can specify compensationType. Each successful visit appends immutable
input/output material to the compensation log. Permanent failure cancels other
execution and creates compensation tasks in reverse completion order. Those tasks
use the same leases, retries, deadlines and audit. Final status is COMPENSATED or
COMPENSATION_FAILED; terminal replay creates a new instance with explicit lineage.

WorkflowObserver emits process-local counters and duration summaries after a
successful persistence operation; observer failure never changes persisted results.
PrometheusMetrics also reads durable queue, active-task, workflow and worker gauges.
OutboxDispatcher records broker publication failures and duration. Readiness checks
the database, and liveness reports the HTTP process.
