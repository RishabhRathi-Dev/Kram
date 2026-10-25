# Kram

**Kram** is a distributed workflow and job orchestration engine built in **Java 25**.

It is designed for long-running, stateful, distributed workflows where work must be scheduled, executed by multiple workers, retried after failure, persisted, and coordinated reliably.

Kram focuses on the problems behind distributed execution:

**scheduling → coordination → state → retries → failure recovery → idempotency → security**

Kram is intentionally designed to work with different message brokers.

**Setu is the default broker implementation, while Kafka is an alternative.**

## Implementation status and quick start

The first implementation is a local, in-process foundation using hexagonal architecture.
The sections below describe the wider target system; they are not all implemented yet.

Implemented:

* Immutable workflow/task state and DAG validation (duplicate IDs, missing dependencies, cycles)
* Dependency scheduling, task priority, and a per-workflow execution concurrency limit
* Atomic task claims, lease tokens, explicit starts, heartbeats, and timeout recovery
* Bounded exponential retries, permanent failure/dead-letter state, and cancellation of remaining tasks
* Idempotent completion reports and stable task idempotency keys for handlers
* A thread-safe in-memory repository, client API adapter, synchronous local worker, and runnable DAG demo
* Broker-neutral transport contracts for future Setu/Kafka adapters

Requires **JDK 25** and **Maven 3.9+**. From the repository root:

```powershell
mvn test
./scripts/run-demo.ps1
```

For the full suite, use `mvn -Pcoverage clean verify`; add the `stress` profile for
competing-worker checks. GitHub Actions runs Linux/Windows verification and JMH
benchmark checks. IntelliJ users can select the shared **Kram Run All** configuration.
See [development, CI, benchmarking, and IntelliJ setup](docs/development.md).

The demo executes `validate -> [process-a, process-b] -> finalize` and prints a
`COMPLETED` workflow. It drains available work sequentially; the engine supports
competing local workers through atomic claims. A `false` result from `runOnce`
only means no work is available now: retrying tasks may become eligible later.

See [the architecture guide](docs/architecture.md) for boundaries and extension points.
PostgreSQL durability, real broker adapters, HTTP/TLS/JWT, worker registration,
background scheduling, cron schedules, compensation, and metrics are future work.
In-memory state does not survive process restarts. Handlers must deduplicate their
own external side effects; Kram does not promise exactly-once execution.

---

# 1. Goals

Kram aims to provide:

* Workflow/DAG execution
* Distributed task scheduling
* Multiple worker execution
* Durable workflow state
* Task leasing
* Retries and exponential backoff
* Timeouts
* Worker failure detection
* Idempotent task execution
* Concurrency limits
* Scheduled workflows
* Dead-letter / permanent failure handling
* Saga-style compensation
* Secure service-to-service communication
* Replaceable message broker implementations
* Failure recovery across restarts
* Execution and scheduling metrics

The central design principle is:

> **Kram decides what work needs to happen, when it happens, and whether it succeeded — independently of the underlying message broker.**

---

# 2. High-Level Architecture

```text
                         ┌──────────────────┐
                         │ Workflow Client  │
                         └────────┬─────────┘
                                  │
                              HTTPS/TLS
                                  │
                                  ▼
                         ┌──────────────────┐
                         │    Kram API      │
                         │                  │
                         │ Auth             │
                         │ Validation       │
                         │ Workflow API     │
                         └────────┬─────────┘
                                  │
                                  ▼
                         ┌──────────────────┐
                         │  Kram Engine     │
                         │                  │
                         │ Scheduler        │
                         │ State Machine    │
                         │ Retry Manager    │
                         │ Lease Manager    │
                         │ Coordinator      │
                         └────────┬─────────┘
                                  │
                                  ▼
                    ┌──────────────────────────┐
                    │    Message Broker API    │
                    │                          │
                    │ MessagePublisher         │
                    │ MessageSubscriber         │
                    └────────────┬─────────────┘
                                 │
                    ┌────────────┴────────────┐
                    │                         │
                    ▼                         ▼
             ┌──────────────┐         ┌──────────────┐
             │     Setu     │         │    Kafka     │
             │   Adapter    │         │   Adapter    │
             └──────┬───────┘         └──────┬───────┘
                    │                         │
                    └────────────┬────────────┘
                                 ▼
                         ┌──────────────────┐
                         │     Workers      │
                         │                  │
                         │ Task Execution   │
                         │ Heartbeats       │
                         │ Results          │
                         └────────┬─────────┘
                                  │
                                  ▼
                         ┌──────────────────┐
                         │   PostgreSQL     │
                         │                  │
                         │ Workflow State   │
                         │ Task State       │
                         │ Leases           │
                         │ Execution Data   │
                         └──────────────────┘
```

---

# 3. Architectural Principle: Replaceable Broker

Kram must **not** depend directly on Setu or Kafka.

Instead, the engine communicates through interfaces.

For example:

```text
MessagePublisher
MessageSubscriber
```

Implementations:

```text
SetuMessagePublisher
SetuMessageSubscriber

KafkaMessagePublisher
KafkaMessageSubscriber
```

The dependency direction is:

```text
Kram Engine
     │
     ▼
Broker Interface
     │
     ├───────────────┐
     ▼               ▼
 Setu Adapter     Kafka Adapter
```

Therefore:

```text
Setu → Kafka
```

can be changed without modifying:

```text
Scheduler
Retry Manager
Workflow Engine
Task State Machine
Worker Coordination
```

This separation is one of the central architectural goals of Kram.

---

# 4. Workflow Model

A workflow is a directed graph of tasks.

Example:

```text
        ┌───────────┐
        │ Validate  │
        └─────┬─────┘
              │
       ┌──────┴──────┐
       ▼             ▼
┌────────────┐ ┌────────────┐
│ Process A  │ │ Process B  │
└─────┬──────┘ └─────┬──────┘
      │               │
      └───────┬───────┘
              ▼
       ┌────────────┐
       │ Finalize   │
       └────────────┘
```

Each task contains information such as:

```text
task_id
workflow_id
task_type
dependencies
timeout
retry_policy
priority
execution_constraints
```

---

# 5. Workflow State Machine

Workflow state must be explicit.

Example:

```text
CREATED
   │
   ▼
RUNNING
   │
   ├──────────────► FAILED
   │                  │
   │                  ▼
   │               RETRYING
   │                  │
   │                  └────► RUNNING
   │
   └──────────────► COMPLETED
```

Task state can similarly be represented as:

```text
PENDING
  │
  ▼
SCHEDULED
  │
  ▼
LEASED
  │
  ▼
RUNNING
  │
  ├────► SUCCESS
  │
  └────► FAILED
             │
             ▼
          RETRYING
```

Explicit state transitions make failure recovery and observability easier.

---

# 6. Scheduler

The scheduler determines which tasks are eligible to execute.

It evaluates:

* Dependency completion
* Workflow state
* Retry eligibility
* Scheduling time
* Concurrency limits
* Worker availability
* Task priority
* Lease status

Conceptually:

```text
Workflow State
      │
      ▼
Dependency Resolver
      │
      ▼
Eligible Tasks
      │
      ▼
Scheduler
      │
      ▼
Task Queue
      │
      ▼
Worker
```

---

# 7. Task Leasing

A worker should not permanently own a task.

Instead, Kram uses a lease.

```text
Task
 │
 ▼
LEASED
 │
 │ heartbeat
 ▼
RUNNING
```

If the worker disappears:

```text
Worker
   X
   │
   ▼
Heartbeat timeout
   │
   ▼
Lease expires
   │
   ▼
Task becomes eligible
   │
   ▼
Another worker
```

This prevents a failed worker from permanently blocking workflow execution.

---

# 8. Worker Model

Workers are execution nodes.

A worker:

1. Registers with Kram
2. Authenticates
3. Receives task
4. Acquires/validates lease
5. Executes task
6. Sends heartbeat
7. Reports result
8. Releases task

Conceptually:

```text
             Kram
               │
               │ task
               ▼
        ┌──────────────┐
        │    Worker    │
        └──────┬───────┘
               │
          execute task
               │
               ▼
        ┌──────────────┐
        │ Task Result  │
        └──────┬───────┘
               │
               ▼
             Kram
```

---

# 9. Retry System

Retries should be explicit and persisted.

Example:

```text
Attempt 1
   │
   ▼
FAILED
   │
   ▼
Backoff
   │
   ▼
Attempt 2
   │
   ▼
FAILED
   │
   ▼
Backoff
   │
   ▼
Attempt 3
```

Potential retry policy:

```text
initialDelay = 1s
multiplier   = 2
maxDelay     = 60s
maxAttempts  = 5
```

Retry state belongs to the workflow/task state rather than only in memory.

This ensures retries survive Kram restarts.

---

# 10. Idempotency

Distributed execution can produce duplicate execution.

For example:

```text
Worker executes task
       │
       ▼
Task completes
       │
       X
Network failure before result reaches Kram
       │
       ▼
Kram assumes task failed
       │
       ▼
Task executes again
```

Therefore Kram should support idempotency mechanisms such as:

```text
workflow_id
task_id
execution_id
attempt
idempotency_key
```

Task execution should be designed around **at-least-once delivery with idempotent processing**, rather than assuming distributed execution is exactly-once.

---

# 11. PostgreSQL

PostgreSQL stores durable orchestration state.

Potential entities:

```text
workflows
workflow_tasks
task_dependencies
task_executions
workers
task_leases
retry_state
workflow_events
scheduled_workflows
```

Example:

```text
task_executions

execution_id
workflow_id
task_id
worker_id
attempt
status
started_at
completed_at
error
```

Unlike Setu, Kram's PostgreSQL database is part of the core durable state model.

---

# 12. Message Broker Integration

Kram uses messaging for task/event transport.

The broker is intentionally abstracted.

```text
Kram
 │
 ▼
MessagePublisher
 │
 ├──── Setu
 │
 └──── Kafka
```

Example conceptual interface:

```text
publish(topic, key, payload)

subscribe(topic, consumerGroup)

ack(message)

nack(message)
```

The exact API can evolve as the broker semantics become clearer.

---

# 13. Setu Integration

Setu is the default development broker.

```text
Kram
 │
 ▼
SetuMessagePublisher
 │
 ▼
Setu
 │
 ▼
Worker
```

This allows the two projects to demonstrate integration while preserving architectural independence.

Kram should never directly call Setu internals.

---

# 14. Kafka Integration

Kafka provides an industry-standard alternative.

```text
Kram
 │
 ▼
KafkaMessagePublisher
 │
 ▼
Kafka
 │
 ▼
Worker
```

The Kram engine should behave identically regardless of which broker adapter is selected.

---

# 15. Security Architecture

Security is part of the architecture rather than an afterthought.

External API:

```text
Client
   │
   │ HTTPS
   │ JWT
   ▼
Kram API
```

Internal communication:

```text
Kram API
    │
    │ mTLS
    ▼
Kram Engine
    │
    │ mTLS
    ▼
Workers
```

### TLS

TLS protects communication in transit.

### mTLS

Mutual TLS provides service identity:

```text
Kram ─────── Worker
   │            │
   └── both authenticate
       each other
```

### JWT

JWT/OAuth-based authorization can represent:

```text
who the caller is
what they are allowed to do
```

The distinction is:

```text
mTLS → service identity

JWT/OAuth → authorization / access control
```

---

# 16. Certificate Generation

Development certificates can be generated using a small local CA.

Example:

```text
certs/
├── ca.crt
├── ca.key
├── kram-server.crt
├── kram-server.key
├── worker-1.crt
└── worker-1.key
```

The CA signs service certificates.

```text
                 Local CA
                    │
          ┌─────────┴─────────┐
          ▼                   ▼
     Kram Server           Worker
     certificate            certificate
```

Development certificate generation should be automated through scripts.

Private keys must never be committed to source control.

For Kubernetes deployments, certificates can eventually be mounted through Kubernetes Secrets or an appropriate certificate-management mechanism.

---

# 17. Credential Lifecycle

Security should cover the complete lifecycle:

```text
Generate
   │
   ▼
Provision
   │
   ▼
Validate
   │
   ▼
Rotate
   │
   ▼
Revoke
```

The system should avoid:

* Hard-coded credentials
* Secrets in Git
* Secrets baked into container images
* Long-lived credentials where avoidable

Certificate rotation can eventually be implemented without restarting the entire orchestration system.

---

# 18. Failure Recovery

Kram should explicitly handle:

### Worker failure

```text
Worker
  X
  │
  ▼
Heartbeat timeout
  │
  ▼
Lease expiration
  │
  ▼
Task rescheduled
```

### Scheduler failure

Persisted state allows another scheduler instance to recover work.

### Kram restart

```text
Restart
   │
   ▼
Load workflow state
   │
   ▼
Identify unfinished tasks
   │
   ▼
Recover leases
   │
   ▼
Resume scheduling
```

### Broker failure

Kram should distinguish:

```text
task execution state
```

from:

```text
message transport state
```

This separation makes broker recovery manageable.

---

# 19. Saga / Compensation

For workflows involving multiple side effects:

```text
Step A
  │
  ▼
Step B
  │
  ▼
Step C
  │
  X
  │
  ▼
Compensate B
  │
  ▼
Compensate A
```

Kram can model compensation actions explicitly.

Example:

```text
Reserve inventory
Charge payment
Create shipment
```

If shipment creation permanently fails:

```text
Cancel payment
Release inventory
```

This demonstrates distributed transaction reasoning without pretending that distributed systems can provide a simple global ACID transaction.

---

# 20. Concurrency Control

Kram should support configurable concurrency limits.

Examples:

```text
Maximum workers per workflow
Maximum concurrent tasks
Maximum executions per task type
Maximum executions per worker
```

Example:

```text
Workflow A
 ├── Task 1
 ├── Task 2
 ├── Task 3
 ├── Task 4
 └── Task 5

Concurrency limit = 2
```

Only two tasks execute simultaneously.

This prevents uncontrolled resource consumption.

---

# 21. Scheduled Workflows

Kram can support workflows that execute:

```text
once
periodically
at a specified time
after a delay
```

Example:

```text
Workflow
   │
   ▼
Schedule
   │
   ▼
Scheduler
   │
   ▼
Create Execution
   │
   ▼
Tasks
```

Scheduling metadata should be persisted so schedules survive restarts.

---

# 22. Dead-Letter Handling

A task that exceeds its retry policy should become permanently failed.

```text
FAILED
  │
  ▼
Retry
  │
  ▼
Retry
  │
  ▼
Max attempts
  │
  ▼
DEAD LETTER
```

Dead-letter information should include enough metadata for investigation and replay.

---

# 23. Observability

Kram should expose metrics around:

```text
workflow submissions
active workflows
workflow completion latency
task throughput
task scheduling latency
task execution latency
retry count
failure rate
active workers
worker heartbeat latency
lease expirations
queue depth
broker publish latency
broker consumption latency
```

Useful latency measurements:

```text
workflow submission → scheduling

task eligible → dispatched

task dispatched → started

task started → completed
```

This makes scheduler bottlenecks distinguishable from worker or broker bottlenecks.

---

# 24. Project Structure

```text
kram/
│
├── pom.xml
│
├── README.md
│
├── kram-api/
│   ├── pom.xml
│   └── src/
│       ├── main/java/
│       │   └── io/kram/api/
│       │       ├── workflow/
│       │       ├── task/
│       │       ├── worker/
│       │       ├── execution/
│       │       └── dto/
│       └── test/java/
│
├── kram-engine/
│   ├── pom.xml
│   └── src/
│       ├── main/java/
│       │   └── io/kram/engine/
│       │       ├── workflow/
│       │       ├── scheduler/
│       │       ├── state/
│       │       ├── retry/
│       │       ├── lease/
│       │       ├── dependency/
│       │       ├── compensation/
│       │       └── concurrency/
│       └── test/java/
│
├── kram-worker/
│   ├── pom.xml
│   └── src/
│       ├── main/java/
│       │   └── io/kram/worker/
│       │       ├── registration/
│       │       ├── execution/
│       │       ├── heartbeat/
│       │       ├── lifecycle/
│       │       └── handler/
│       └── test/java/
│
├── kram-broker/
│   ├── pom.xml
│   └── src/
│       ├── main/java/
│       │   └── io/kram/broker/
│       │       ├── MessagePublisher.java
│       │       ├── MessageSubscriber.java
│       │       ├── Message.java
│       │       ├── ConsumerHandle.java
│       │       └── BrokerConfiguration.java
│       └── test/java/
│
├── kram-broker-setu/
│   ├── pom.xml
│   └── src/
│       └── main/java/
│           └── io/kram/broker/setu/
│               ├── SetuMessagePublisher.java
│               ├── SetuMessageSubscriber.java
│               └── SetuBrokerConfiguration.java
│
├── kram-broker-kafka/
│   ├── pom.xml
│   └── src/
│       └── main/java/
│           └── io/kram/broker/kafka/
│               ├── KafkaMessagePublisher.java
│               ├── KafkaMessageSubscriber.java
│               └── KafkaBrokerConfiguration.java
│
├── kram-persistence/
│   ├── pom.xml
│   └── src/
│       ├── main/java/
│       │   └── io/kram/persistence/
│       │       ├── workflow/
│       │       ├── task/
│       │       ├── execution/
│       │       ├── lease/
│       │       ├── worker/
│       │       └── repository/
│       └── test/java/
│
├── kram-security/
│   ├── pom.xml
│   └── src/
│       ├── main/java/
│       │   └── io/kram/security/
│       │       ├── tls/
│       │       ├── mtls/
│       │       ├── jwt/
│       │       ├── authorization/
│       │       └── certificates/
│       └── test/java/
│
├── kram-server/
│   ├── pom.xml
│   └── src/
│       ├── main/java/
│       │   └── io/kram/server/
│       │       ├── http/
│       │       ├── routing/
│       │       ├── middleware/
│       │       └── configuration/
│       └── test/java/
│
├── kram-benchmark/
│   ├── pom.xml
│   └── src/
│       ├── main/java/
│       │   └── io/kram/benchmark/
│       │       ├── scheduling/
│       │       ├── throughput/
│       │       ├── failure/
│       │       └── broker/
│       └── resources/
│
├── config/
│   └── kram.yaml
│
├── scripts/
│   ├── generate-certs.sh
│   ├── start-kram.sh
│   ├── start-worker.sh
│   └── benchmark.sh
│
├── docker/
│   └── Dockerfile
│
└── deploy/
    └── kubernetes/
        ├── kram/
        ├── worker/
        ├── postgres/
        └── secrets/
```

---

# 25. Module Responsibilities

| Module              | Responsibility                                           |
| ------------------- | -------------------------------------------------------- |
| `kram-api`          | Workflow/task API contracts and DTOs                     |
| `kram-engine`       | Scheduling, state machine, retries, leases, coordination |
| `kram-worker`       | Worker registration, execution, heartbeat                |
| `kram-broker`       | Broker abstraction                                       |
| `kram-broker-setu`  | Setu adapter                                             |
| `kram-broker-kafka` | Kafka adapter                                            |
| `kram-persistence`  | PostgreSQL persistence                                   |
| `kram-security`     | TLS, mTLS, JWT, authorization                            |
| `kram-server`       | HTTP API server                                          |
| `kram-benchmark`    | Performance and failure testing                          |

The critical dependency direction is:

```text
                  kram-engine
                       │
                       ▼
                 kram-broker
                  /         \
                 ▼           ▼
        broker-setu       broker-kafka
```

The engine must never depend on either concrete implementation.

---

# 26. Example Deployment

A basic deployment can look like:

```text
                 Client
                   │
                HTTPS
                   │
                   ▼
              Kram API
                   │
                   ▼
              Kram Engine
              /         \
             /           \
         PostgreSQL      Broker
                           │
                     ┌─────┴─────┐
                     │           │
                   Setu        Kafka
                     │           │
                     └─────┬─────┘
                           │
                      ┌────┴────┐
                      ▼         ▼
                   Worker 1  Worker 2
```

Kram can therefore be deployed with:

```text
Kram + Setu
```

for the complete portfolio system, or:

```text
Kram + Kafka
```

to demonstrate integration with an established production messaging platform.

---

# 27. Technology Stack

* Java 25
* Maven
* PostgreSQL
* Setu
* Kafka
* Java concurrency APIs
* HTTP/HTTPS
* TLS
* X.509
* mTLS
* JWT / OAuth 2.0 where appropriate
* Docker
* Kubernetes
* JUnit
* Benchmarking / observability tooling

---

# 28. Success Criteria

Kram is successful when it can demonstrate:

* Reliable execution across multiple workers
* Durable workflow state
* Correct task state transitions
* Retry and exponential backoff
* Task leasing
* Worker failure recovery
* Scheduler recovery
* Idempotent task execution
* Concurrency control
* Scheduled workflows
* Dead-letter handling
* Saga-style compensation
* Secure service-to-service communication
* Certificate/credential lifecycle
* Measured scheduling and execution latency
* Setu/Kafka broker interchangeability

### Core Principle

> **Kram decides what work needs to happen, when it happens, and whether it succeeded — securely and independently of the underlying message broker.**
