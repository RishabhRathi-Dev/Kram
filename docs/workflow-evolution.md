# Graph workflows and evolution

This guide explains execution graphs, task identities, revision publication, and
the migration of existing workflow instances. For interactive authoring, see the
[console guide](../kram-console/README.md). For request schemas and authentication,
use the [HTTP API reference](runtime.md#http-api).

## Contents

- [Definitions, drafts, and instances](#definitions-drafts-and-instances)
- [Long-running instances and older revisions](#long-running-instances-and-older-revisions)
- [Graph execution](#graph-execution)
- [Task adapters and actors](#task-adapters-and-actors)
- [Instance audit trail](#instance-audit-trail)
- [Previewing a workflow change](#previewing-a-workflow-change)
- [Mandatory migration mappings](#mandatory-migration-mappings)

## Definitions, drafts, and instances

| Object | Identity and version | Lifecycle |
| --- | --- | --- |
| Draft | UUID and independent draft `version` | Editable definition/editor JSON; can be incomplete and creates no execution |
| Definition | Workflow `name` and immutable `revision` | Validated executable configuration; each successor is published as a new revision |
| Instance | UUID and independent concurrency `version` | A run pinned to a definition revision, with task visits, leases, and audit history |

Revision 1 can be registered without starting a run through `POST /definitions`,
or registered by the first submission to `POST /workflows`. Later submissions
must use the exact current definition. Publish changes through
`POST /definitions/{name}/versions` or the `WorkflowOperations.publish` Java port.
Definition history retains every revision, migration plan, author, and timestamp.

Saving a draft, publishing a definition, and starting a run are separate actions.
An instance can continue on an older revision after a new revision is published.
Never substitute a definition revision for an instance or draft concurrency
version when applying a reviewed change.

## Long-running instances and older revisions

Publication and instance migration are separate choices. Both publication and its
preview accept a `mode`:

| Mode | Existing instances | New submissions, schedules, and replays |
| --- | --- | --- |
| `MIGRATE_ALL` (API default) | Migrate the entire family atomically, including instances several revisions behind | Use the new revision |
| `KEEP_EXISTING` | Continue using their own immutable definition and current execution state | Use the new revision |

For long-running workflows, use `KEEP_EXISTING` to release new business logic
without revoking existing leases or changing a human's outstanding task. A short
workflow can simply finish on its original revision. A long workflow can also
finish there, or move to a newer published revision when the consumer chooses.
Keep handlers for older task types available while those instances still need
them. Definition versioning does not version the external worker code itself.

To preview an instance that is two or more versions behind, call:

```http
POST /workflows/{id}/migration/preview
Authorization: Bearer <operator-token>
Content-Type: application/json

{}
```

Authentication requires `definition:write`. An omitted or zero `targetRevision`
resolves the latest published revision under the repository lock. A positive
`targetRevision` selects a specific published revision. With no `migration`, Kram
uses the stored revision mappings, for example v1 → v2 → v3. Each instance result
includes `fromRevision`, `toRevision`, `appliedRevisions`, and its concurrency
`version`. Previewing changes no state.

Apply the reviewed target with the exact returned instance version:

```http
POST /workflows/{id}/migrate
Authorization: Bearer <operator-token>
Content-Type: application/json

{"targetRevision": 3, "expectedVersion": 7}
```

`expectedVersion` is the instance concurrency version, not its definition revision.
The mutation requires an explicit positive target and commits the whole route,
audit events, and one final outbox notification in one transaction. Intermediate
revisions only transform state: no handlers run, no intermediate snapshot is
committed, and a live workflow cannot become completed early and skip work added
by the final revision. Intermediate result invalidations are retained. Each applied
revision is recorded in the audit trail, together with the mapping decisions.

If a worker advances or heartbeats the instance after preview, migration returns
HTTP 409 without changes. Preview the new state before retrying. If v4 is published
after a preview targeting v3, that request still targets v3; it never silently
retargets to v4. Preview again with `{}` to choose the latest. A same-revision
request with a current instance version and no mapping is a no-op and preserves
leases. Replaying a successful request with its old `expectedVersion` returns 409;
read the instance to confirm its current revision. Downgrades are rejected.

Some historical mappings may be incompatible with an old instance's current graph
position. Preview reports the failing revision and blocker. Supply an explicit
`migration` mapping from that instance's source revision directly to the target
in both requests to bypass those intermediate mappings. Direct plans can rename,
reset, remove, and resume work using the same validation as ordinary migrations;
they cover every source node. The target must already be published. A direct plan
does not automatically inherit intermediate resets, so the author must account
for those business changes. In saved-route previews, `migration` remains null;
the displayed task impacts are not a replacement direct plan.

For a family containing v1, v2, and v3 instances, `MIGRATE_ALL` publication of v4
evaluates each instance's complete route to v4 before committing. One incompatible
instance rolls back that publication. Use `KEEP_EXISTING` to release v4 independently,
then migrate individual instances with suitable plans. Definition history and
instance snapshots retain the information needed to continue after a server restart.

## Graph execution

Choose one execution model per definition:

| Model | Configuration | Use case |
| --- | --- | --- |
| Dependency DAG | Task `dependencies`; `graph` is `null` | Acyclic prerequisites, parallel branches, and dependency joins |
| Routed graph | `graph` with named outcome edges; all task `dependencies` are empty | Conditional paths, bounded loops, and explicit fork/join pairs |

For a dependency DAG, a node becomes eligible only when every dependency succeeds.
Cycles are rejected during definition validation. The
[diamond example](../examples/diamond.json) demonstrates parallel dependencies.

```mermaid
flowchart LR
    validate["validate"] --> a["a"]
    validate --> b["b"]
    a --> finish["finish"]
    b --> finish
```

After `validate` succeeds, `a` and `b` can run in parallel. `finish` becomes
eligible only after both succeed. All four tasks use the machine `echo` handler;
the example permits two concurrent tasks.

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
without an explicit join are rejected. See the
[parallel loop example](../examples/parallel-loop.json).

```mermaid
flowchart LR
    fork["fork · entry"] -->|default| a["a"]
    fork -->|default| b["b"]
    a -->|default| review{"review · human join"}
    b -->|default| review
    review -->|again| fork
    review -->|approve| finish["finish · sink"]
```

In that example, `review` waits for both branches of the current fork visit.
The human's `again` outcome starts another pass; `approve` routes to `finish`.
Each pass gets its own fork visit, so an earlier arrival cannot satisfy a later
join. The example sets `maxVisits` to 10,000.

`maxVisits` bounds routed execution. The Java convenience constructors use 10,000;
JSON definitions must supply a positive `maxVisits` and a `forkJoins` object,
which can be empty. Reaching the limit before the sink fails the workflow and
runs configured compensation. Waiting for a human consumes no visits, but the
ordinary task lease and execution timeout still apply.

Each node visit gets a fresh execution key, independent of retries. The handler's
idempotency key is `workflowId/executionKey`. Retries retain it; another loop visit
gets a new one. Success receipts in the audit trail make duplicate completion
reports harmless even after the node has been revisited. Older failed attempts
remain fenced. Deduplication of external side effects remains the handler's job.

## Task adapters and actors

`TaskDefinition.kind` is an open string. Java convenience constructors default it
to `"machine"`; JSON task definitions must supply it explicitly. `type` selects a
handler within the kind. Adding a human, webhook,
external-agent, or other adapter does not require changing the engine state machine.

`LocalWorker` claims only machine tasks. `HumanTaskApi` claims only human tasks and
exposes start, heartbeat, and completion commands. Custom adapters call
`claim(instanceId, actor, kinds, types, leaseDuration)`; an empty type set accepts all
handler types within the explicitly selected kinds. Long human actions need a
suitable lease and timeout, or heartbeats, just like other work.

Actor identity is supplied by a trusted inbound adapter. A claimant's identity is
retained for later commands using its lease token. The HTTP adapter verifies JWT
identity/scopes and optionally binds the mTLS SAN to that identity. It then calls
the engine's `AuthenticatedTaskOperations` port, which checks task ownership and
fences worker membership generations. Local Java adapters remain trusted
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

## Previewing a workflow change

Consumers can publish a successor revision while instances are running, waiting
for a human, retrying, compensating, or already terminal. Use this review sequence:

1. Prepare a complete successor definition with the same name and revision
   `current + 1`.
2. Choose `KEEP_EXISTING` or `MIGRATE_ALL` explicitly and request a preview.
3. Review the suggested mapping, affected instances, reset work, and blockers.
4. Edit the mapping and preview again until it matches the intended business change.
5. Publish the same definition, mapping, and mode. Refresh the preview if the
   server rejects a conflict or a newly incompatible instance.

For example, the following complete candidate assumes `approval` already has
revision 1. It proposes a single human review task and keeps existing runs on
their current definitions:

```http
POST /definitions/approval/versions/preview
Authorization: Bearer <operator-token>
Content-Type: application/json

{
  "mode": "KEEP_EXISTING",
  "definition": {
    "name": "approval",
    "revision": 2,
    "concurrencyLimit": 1,
    "tasks": [{
      "id": "review",
      "kind": "human",
      "type": "approval",
      "dependencies": [],
      "input": {"message": "Review this request"},
      "timeout": "PT30M",
      "retryPolicy": {
        "maxAttempts": 3,
        "initialDelay": "PT1S",
        "multiplier": 2,
        "maxDelay": "PT30S"
      },
      "priority": 0,
      "compensationType": null
    }],
    "graph": null
  }
}
```

The endpoint requires `definition:write`, like publication. Omit `migration` to get a
suggested mapping: identical tasks with the same ID keep their results, changed
tasks with the same ID reset, removed IDs are explicitly removed, and new IDs
become new work. Renames and business equivalence require review; a changed timeout
or priority also counts as a changed task. The suggestion never chooses a resume
point or publishes anything automatically.

The response contains `fromRevision`, `toRevision`, `migration`, `instanceCount`,
`migratable`, definition-level `blockers`, and `instances`. Each instance identifies
its UUID, concurrency version, current/resulting status, task changes, and any
blockers, source/target revisions, and `appliedRevisions`. In publication previews,
the top-level `fromRevision` is the latest catalog revision; individual instances
may start earlier. Task actions are `PRESERVE`, `REQUEUE`, `RESET`, `REMOVE`, or `ADD`;
`before`/`after` show the task statuses and `leaseRevoked` identifies fenced work.
This includes resets of downstream DAG results caused by invalidated prerequisites.
Outputs, task input, lease tokens, and audit contents are excluded. A valid preview
request returns HTTP 200 even when `migratable` is false. Definition-level errors
appear in `blockers`; instance-specific errors appear on the affected instances.

Edit the returned `migration` as needed, then preview again with
`{"definition": ..., "migration": ...}`. A removed active node or incompatible
fork/join state needs an explicit `resumeAt` in the new routed graph. Resetting a
completed routed task also requires a resume point so a recorded join arrival
cannot silently stand in for work that should rerun. A resume point applies to
every unfinished instance migrating through that plan, so choose it to match their
business state. An instance-specific direct plan lets consumers choose different
resume points for different instances. Terminal and compensating instances retain
their existing lifecycle.

Publish the reviewed definition and mapping to
`POST /definitions/{name}/versions`. Publication still requires an explicit mapping.
Set `mode` to `KEEP_EXISTING` in both requests to release a revision for new
instances only. Such previews validate the proposed revision mapping and report
zero affected instances; they do not claim that old instances can migrate through
it. Use the instance preview when ready to move an old instance.
Preview runs against a consistent family snapshot and changes no workflow,
definition history, audit, or outbox. It does not reserve state: workers may move
between preview and publication. `MIGRATE_ALL` publication revalidates every current instance
under the family lock and either commits everything or commits nothing. Refresh
the preview after a conflict or rejected publication. The family is briefly locked
while either operation evaluates its instances; large families need sufficient
request time and memory.

Java consumers can use `WorkflowApi.preview(next, null, actor)` or the
`WorkflowOperations.preview` input port. Use `preview.migration()` as the starting
point for an explicit plan passed to `publish`. The Python example provides the
same flow from the command line. Run these commands from the repository root
after configuring the [example credentials](../examples/python/README.md):

```powershell
python examples/python/migrate.py --definition next-definition.json --keep-existing --plan-out migration.json
# Review migration.json and the preview, then validate the reviewed mapping:
python examples/python/migrate.py --definition next-definition.json --migration migration.json --keep-existing
python examples/python/migrate.py --definition next-definition.json --migration migration.json --keep-existing --publish
```

Omit `--keep-existing` in all three commands only when intentionally reviewing and
publishing a `MIGRATE_ALL` change.

The script uses the standard example connection options (`--url`, `--token-file`,
`--ca-file`, and optional mTLS files). It prints the preview as JSON and exits with
code 2 for a blocked plan. `--publish` first previews the explicit plan and only
publishes if it passes; the server still revalidates the transaction. `--plan-out`
refuses to overwrite an existing file.

## Mandatory migration mappings

Every published successor must be exactly `current + 1` and retain the definition
name. An instance's direct migration can connect any earlier revision to a newer
published revision of that family. Its `MigrationPlan.nodes` must cover exactly
every source node. Each decision
selects one of these policies:

| Java decision | JSON entry under the source node ID | Meaning |
| --- | --- | --- |
| `Node.keep("newId")` | `{"target":"newId","reset":false}` | Map or rename the node; retain successful output and execution identity |
| `Node.reset("newId")` | `{"target":"newId","reset":true}` | Reset to a fresh execution identity and discard the current output |
| `Node.remove()` | `{"target":"","reset":false}` | Remove the old node explicitly |
| Unmapped new node | No source entry | Introduce fresh pending work |

Targets must exist and be unique; merges and splits require explicit application
logic outside the migration format. Preserving a success is the author's
assertion that the output is still valid under the new task definition. Reset nodes
whose changed input or business logic invalidates their previous result.

```java
var mapping = new MigrationPlan(Map.of(
    "review", MigrationPlan.Node.keep("approval"),
    "finish", MigrationPlan.Node.keep("finish")), null);
operations.publish(version2, mapping, new Actor("human", "designer"));
```

`MIGRATE_ALL` publication computes and validates every replacement before committing anything.
Definition history, all instances, and migration audit events become visible
atomically. A concurrent claim or submission cannot escape that all-instance
migration. `KEEP_EXISTING` deliberately retains older instances. A competing
publisher must refresh after a revision conflict. The local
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
