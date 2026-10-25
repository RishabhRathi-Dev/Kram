# Graph workflows and evolution

Kram distinguishes workflow definitions (immutable name/revision pairs) from
instances (UUIDs with execution state and an independent concurrency version).
The first submission registers revision 1. Later submissions must use the exact
current definition. Changes use `WorkflowOperations.publish`, never an in-place edit.
Definition history retains every revision, migration plan, author, and timestamp.

## Graph execution

For parallel DAGs, use `TaskDefinition.dependencies`. A node becomes eligible only
when every dependency succeeds. This preserves the existing fork/join scheduler.

For outcome routing and loops, provide a `WorkflowGraph`. Its tasks have empty
dependency sets. Edges have `from`, `outcome`, and `to` fields. Multiple destinations
for one `(from, outcome)` create a parallel fork and require a declared join in
`forkJoins`. There is one entry and one sink. The sink has
no outgoing edges, every node is reachable from the entry, and every node has a
path to the sink. Invalid graphs fail at definition construction.

```java
var graph = new WorkflowGraph("review", "finish", List.of(
    new WorkflowGraph.Edge("review", "revise", "review"),
    new WorkflowGraph.Edge("review", "approve", "finish")));
var definition = new WorkflowDefinition("approval", tasks, 1, 1, graph);
```

Successful completion supplies an outcome with `complete(..., output, "approve")`.
The existing completion overload uses `"default"`. Machine handlers can override
`TaskHandler.outcome(output)` to select a named route. An unknown outcome rejects
completion without changing state, allowing a corrected report. The sink completes
the instance and marks unvisited branches `SKIPPED`.

Routed graphs persist active branch contexts and join arrivals by fork visit.
`forkJoins = Map.of("fork", "join")` makes branches wait at `join` until all
branches of that fork visit arrive. Nested forks carry a stack of contexts, and
loops create fresh fork visit IDs. Branches must reach their declared join before
exiting to the sink or revisiting that fork. Concurrent visits to a shared node
without an explicit join are rejected. See `examples/parallel-loop.json`.

`maxVisits` bounds routed execution and defaults to 10,000 successful node visits.
Exceeding it fails the workflow and runs configured compensation. Waiting for a
human consumes no visits, but its ordinary task timeout and lease still apply.

Each node visit gets a fresh execution key, independent of retries. The handler's
idempotency key is `workflowId/executionKey`. Retries retain it; another loop visit
gets a new one. Success receipts in the audit trail make duplicate completion
reports harmless even after the node has been revisited. Older failed attempts
remain fenced. Deduplication of external side effects remains the handler's job.

## Task adapters and actors

`TaskDefinition.kind` is an open string, defaulting to `"machine"` in the existing
constructor. `type` selects a handler within the kind. Adding a human, webhook,
external-agent, or other adapter does not require changing the engine state machine.

`LocalWorker` claims only machine tasks. `HumanTaskApi` claims only human tasks and
exposes start, heartbeat, and completion commands. Custom adapters call
`claim(instanceId, actor, kinds, types, leaseDuration)`; an empty type set accepts all
handler types within the explicitly selected kinds. Long human actions need a
suitable lease and timeout, or heartbeats, just like other work.

Actor identity is supplied by a trusted inbound adapter. A claimant's identity is
retained for later commands using its lease token. The HTTP adapter verifies JWT
identity/scopes, optionally binds mTLS SAN to that identity, checks task ownership,
and fences worker membership generations. Local Java adapters remain trusted
in-process entry points.

## Instance audit trail

Accepted commands append immutable events with an instance-local sequence number,
timestamp, actor kind/id, action, node ID where applicable, and definition revision.
Task deltas include status, attempt, and execution key. Completion events retain the
selected outcome and output, including earlier loop visits. Failure events retain
the reason. Submissions and migrations identify their author; automatic ticks use
the engine's system identity. Rejected commands and duplicate no-ops add no events.

Events are stored in the same optimistic-concurrency write as execution state;
conflicting commands retry without publishing duplicate events. Public workflow
views exclude lease tokens. HTTP summaries omit audit content; paginated audit
access requires `audit:read`. Completion receipts are SHA-256 hashes rather than
credentials. PostgreSQL stores the full history and a verifiable hash chain in the
same transaction as state and outbox intent. Verification checks altered rows and
missing history tails against the instance snapshot. Database administrators remain
trusted; this is not an externally signed ledger. The optional memory adapter
still loses its data on process exit.

## Mandatory migration mappings

Every successor revision must be exactly `current + 1` and retain the definition
name. Its `MigrationPlan.nodes` must cover exactly every previous node. Each decision
selects one of these policies:

| Decision | Meaning |
| --- | --- |
| `Node.keep("newId")` | Map or rename the node; retain successful output and execution identity |
| `new Node("newId", true)` | Reset to a fresh execution identity and discard the current output |
| `Node.remove()` | Remove the old node explicitly |
| Unmapped new node | Introduce fresh pending work |

Targets must exist and be unique; merges and splits require explicit application
logic outside this initial migration format. Preserving a success is the author's
assertion that the output is still valid under the new task definition. Reset nodes
whose changed input or business logic invalidates their previous result.

```java
var mapping = new MigrationPlan(Map.of(
    "review", MigrationPlan.Node.keep("approval"),
    "finish", MigrationPlan.Node.keep("finish")), null);
operations.publish(version2, mapping, new Actor("human", "designer"));
```

Publication computes and validates every replacement before committing anything.
Definition history, all instances, and migration audit events become visible
atomically. A concurrent claim or submission cannot leave an instance on an older
revision. A competing publisher must refresh after a revision conflict. The local
adapter uses one monitor. The PostgreSQL adapter uses a definition-family
transaction advisory lock and one transaction across all affected rows, audit,
outbox, and the definition catalog.

For unfinished instances:

* Old leases are revoked. Unfinished mapped nodes are requeued with their preserved
  execution key and a fresh retry budget. Old workers' later reports are fenced.
* Retained successes stay successful. In a dependency DAG, adding/resetting a
  prerequisite also resets dependent successes transitively, with fresh identities.
* A routed graph maps every active node and its fork/join contexts, including
  partially satisfied joins. Removing an active/context node or changing an active
  fork structure requires `resumeAt`. Changing a dependency DAG to a routed graph
  also requires `resumeAt`.
* An explicit resume at another node creates a fresh visit. A preserved current
  node retains its identity. Authors must choose a resume point that matches the
  business state of every affected instance.

Completed and failed instances receive the new revision and migration audit event
without reopening execution. Retained task results/states remain visible; newly
added or reset nodes are `SKIPPED`. Historical execution facts stay in the audit
trail and old definitions stay in definition history.

In-progress compensation also receives the new revision. Its historical undo
definitions, inputs, and order are retained; outstanding undo leases are fenced
and requeued. Added regular nodes are skipped while compensation completes.

Lease fencing does not interrupt handler code or undo external writes. Preserved
idempotency keys let replacement workers deduplicate already applied effects.
Explicit reset authorizes new work and therefore needs appropriate business logic
if the prior visit had external effects.
