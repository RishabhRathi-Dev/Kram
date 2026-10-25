# Hexagonal architecture

The engine owns orchestration policy and the ports used to drive it and store its state.
Infrastructure modules depend inward on these contracts. The engine has no runtime
dependencies on API, worker, persistence, broker, security, or server modules.

```text
Client adapter (kram-api) ----+
                             |
Local worker (kram-worker) ---+--> WorkflowOperations (input port)
                                      |
                               WorkflowService (application)
                                      |
                               Workflow (domain aggregate)
                                      |
                               WorkflowRepository (output port)
                                      ^
                                      |
                         InMemoryWorkflowRepository (adapter)

kram-server: constructs and connects the concrete components
```

Arrows show calls; the repository implementation imports the engine's contract.
The domain imports only JDK types. Architecture tests guard the engine import boundary.

## Modules

| Module | Current role |
| --- | --- |
| `kram-engine` | Domain, input/output ports, application service; no runtime dependencies |
| `kram-api` | Inbound client adapter and a read model without lease tokens |
| `kram-worker` | Local driving adapter, handler contract, heartbeat callback |
| `kram-persistence` | In-memory implementation of the engine-owned repository port |
| `kram-broker` | Transport contracts: message, publisher, subscriber, delivery acknowledgment |
| `kram-broker-setu`, `kram-broker-kafka` | Reserved concrete adapter modules, depending on broker contracts |
| `kram-server` | Composition root and local demonstration |
| `kram-benchmark` | Forked JMH scheduling, claims, recovery, and local workflow benchmarks |
| `kram-security` | Reserved for subsequent implementation |

Keep ports at meaningful boundaries. Domain entities do not need interfaces,
and the workflow state machine does not need a framework or dependency injection container.

## State and execution

Submission stores a `CREATED` workflow. `tick` or `claim` advances scheduling and
recovers expired work. Dependencies must all be `SUCCESS` before a task becomes
`SCHEDULED`. Claims select the highest priority eligible task (task ID breaks ties)
and enforce the workflow's concurrency limit across `LEASED` and `RUNNING` tasks.

```text
PENDING -> SCHEDULED -> LEASED -> RUNNING -> SUCCESS
                          |        |
                          +--------+--> RETRYING -> SCHEDULED
                                   |
                                   +--> DEAD_LETTER
```

Each claim increments the attempt count and creates a fresh lease token. Every
worker command checks that token and lease expiry. Execution timeout starts at
`start`, independently of lease renewals. Heartbeats cannot revive expired work.
An expired lease consumes an attempt; recovery waits the configured backoff before
reclaiming. `maxAttempts` includes the first execution.

A permanent failure fails the workflow and cancels all unfinished sibling tasks.
Cancellation fences their results; it cannot undo external side effects or stop
handler code already executing. A duplicate success report with the same token
is accepted without changing the stored result. Reports from older attempts fail.

The stable `workflowId/taskId` idempotency key is available in the handler context.
Handlers must apply it at the system where side effects happen. Lease fencing protects
orchestration state, not arbitrary external writes.

All transitions produce immutable snapshots. The repository atomically replaces
the snapshot only when its expected version still matches. The service retries
version conflicts up to 64 times and then surfaces a retryable conflict. This prevents
two local workers from claiming the same attempt. A PostgreSQL implementation must
preserve these semantics across processes, using transactions and conditional updates.

`get` is read-only: it does not expire leases or schedule work. Recovery needs
explicit `tick`/`claim` calls; there is no background scheduler yet. Retry timestamps,
attempt counts, and leases live in repository snapshots, but the current adapter
loses them on process exit. Task state stores the current/latest attempt, not a
complete historical execution log. Payloads and results are string maps initially;
dependency outputs are inspectable but are not automatically mapped into task input.

## Infrastructure extensions

1. Implement `WorkflowRepository` in `kram-persistence` with PostgreSQL and integration
   tests for cross-process atomic claims, retry recovery, and restart durability.
2. Add a task-dispatch output port in the engine when asynchronous dispatch is introduced.
   Broker adapters can translate domain assignments into `kram-broker` messages.
   Persist dispatch intent transactionally (for example, an outbox); state changes and
   publication cannot safely be two unrelated writes. Delivery must still acquire a lease.
3. Implement Setu using its supported external client/protocol, and Kafka using its
   client, entirely outside the engine. Transport acknowledgments do not determine
   task completion. The local demo currently sends no broker messages.
4. Add HTTP request/response mapping and authentication at inbound adapters; wire
   configuration, credentials, and concrete implementations in the server.

The README's original engine-to-broker diagram describes transport flow. Actual
code dependencies point from concrete adapters toward contracts, with no engine
dependency on either broker implementation. Hexagonal architecture fits these
replacement and testability requirements without requiring every future feature now.
