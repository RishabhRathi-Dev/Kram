package io.kram.engine.domain;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/** Immutable aggregate: state and audit events share one repository write. */
public record Workflow(UUID id, WorkflowDefinition definition, WorkflowStatus status,
                       Map<String, TaskExecution> tasks, Instant createdAt, long version,
                       List<AuditEvent> auditTrail, String cursor, GraphRuntime graphRuntime,
                       List<Compensation> compensationLog) {
    public Workflow(UUID id, WorkflowDefinition definition, WorkflowStatus status, Map<String, TaskExecution> tasks,
                    Instant createdAt, long version, List<AuditEvent> auditTrail, String cursor) {
        this(id, definition, status, tasks, createdAt, version, auditTrail, cursor,
                cursor == null ? null : GraphRuntime.initial(cursor), List.of());
    }
    public Workflow {
        tasks = Map.copyOf(tasks);
        auditTrail = List.copyOf(auditTrail);
        compensationLog = List.copyOf(compensationLog);
    }

    public static Workflow create(UUID id, WorkflowDefinition definition, Instant now) {
        return create(id, definition, now, Actor.SYSTEM);
    }

    public static Workflow create(UUID id, WorkflowDefinition definition, Instant now, Actor actor) {
        var tasks = new LinkedHashMap<String, TaskExecution>();
        definition.tasks().forEach(task -> tasks.put(task.id(), TaskExecution.pending(task, now)));
        return new Workflow(id, definition, WorkflowStatus.CREATED, tasks, now, 0,
                List.of(new AuditEvent(1, now, actor, "SUBMITTED", null, definition.revision(), Map.of())),
                definition.graph() == null ? null : definition.graph().entry(),
                definition.graph() == null ? null : GraphRuntime.initial(definition.graph().entry()), List.of());
    }

    public Workflow advance(Instant now) {
        if (terminal()) return this;
        var next = new LinkedHashMap<>(tasks);
        for (var task : tasks.values()) {
            if (task.expired(now)) next.put(task.definition().id(), failed(task, "Lease or execution timeout", now));
        }
        if (next.values().stream().anyMatch(t -> t.status() == TaskStatus.DEAD_LETTER)
                && status != WorkflowStatus.COMPENSATING) return finish(next);
        for (var task : next.values().toArray(TaskExecution[]::new)) {
            boolean eligible = status == WorkflowStatus.COMPENSATING
                    ? task.definition().id().startsWith("compensate/") && task.definition().dependencies().stream().allMatch(dep -> next.get(dep).status() == TaskStatus.SUCCESS)
                    : definition.graph() == null
                    ? task.definition().dependencies().stream().allMatch(dep -> next.get(dep).status() == TaskStatus.SUCCESS)
                    : graphRuntime.active().containsKey(task.definition().id());
            if ((task.status() == TaskStatus.PENDING || task.status() == TaskStatus.RETRYING)
                    && !now.isBefore(task.availableAt()) && eligible) {
                next.put(task.definition().id(), copy(task, TaskStatus.SCHEDULED, task.attempt(), task.availableAt(), null, null, Map.of(), task.error()));
            }
        }
        return finish(next);
    }

    public Workflow claim(String workerId, Duration leaseDuration, UUID token, Instant now) {
        return claim(workerId, Set.of("machine"), Set.of(), leaseDuration, token, now);
    }

    /** Empty types means any handler type; kinds must always be explicit. */
    public Workflow claim(String workerId, Set<String> kinds, Set<String> types, Duration leaseDuration, UUID token, Instant now) {
        positive(leaseDuration);
        Objects.requireNonNull(token);
        if (workerId == null || workerId.isBlank() || kinds.isEmpty()) throw new IllegalArgumentException("Worker id and task kinds are required");
        var ready = advance(now);
        if (ready.terminal() || ready.tasks.values().stream().filter(TaskExecution::active).count() >= definition.concurrencyLimit()) return ready;
        var candidate = ready.tasks.values().stream().filter(t -> t.status() == TaskStatus.SCHEDULED)
                .filter(t -> kinds.contains(t.definition().kind()) && (types.isEmpty() || types.contains(t.definition().type())))
                .sorted(Comparator.<TaskExecution>comparingInt(t -> t.definition().priority()).reversed()
                        .thenComparing(t -> t.definition().id())).findFirst();
        if (candidate.isEmpty()) return ready;
        var task = candidate.get();
        var next = new LinkedHashMap<>(ready.tasks);
        next.put(task.definition().id(), copy(task, TaskStatus.LEASED, task.attempt() + 1, task.availableAt(),
                new TaskLease(token, workerId, now.plus(leaseDuration)), null, Map.of(), task.error()));
        return ready.finish(next);
    }

    public Workflow start(String taskId, UUID token, Instant now) {
        var task = owned(taskId, token, now);
        if (task.status() == TaskStatus.RUNNING) return this;
        return replace(copy(task, TaskStatus.RUNNING, task.attempt(), task.availableAt(), task.lease(), now, task.output(), task.error()));
    }

    public Workflow heartbeat(String taskId, UUID token, Duration duration, Instant now) {
        positive(duration);
        var task = owned(taskId, token, now);
        var expiry = now.plus(duration);
        if (expiry.isBefore(task.lease().expiresAt())) expiry = task.lease().expiresAt();
        return replace(copy(task, task.status(), task.attempt(), task.availableAt(),
                new TaskLease(token, task.lease().workerId(), expiry), task.startedAt(), task.output(), task.error()));
    }

    public Workflow succeed(String taskId, UUID token, Map<String, String> output, Instant now) {
        return succeed(taskId, token, output, "default", now);
    }

    public Workflow succeed(String taskId, UUID token, Map<String, String> output, String outcome, Instant now) {
        // A receipt is a one-way hash, never the lease credential itself.
        var completionReceipt = receipt(token);
        if (auditTrail.stream().anyMatch(e -> e.action().equals("COMPLETED")
                && taskId.equals(e.taskId()) && completionReceipt.equals(e.details().get("receipt")))) return this;
        var task = task(taskId);
        if (task.status() == TaskStatus.SUCCESS && task.lease() != null && task.lease().token().equals(token)) return this;
        task = owned(taskId, token, now);
        if (task.status() != TaskStatus.RUNNING) throw new IllegalStateException("Task has not started");
        var routed = definition.graph() == null || status == WorkflowStatus.COMPENSATING
                ? null : graphRuntime.route(definition.graph(), taskId, outcome);
        var next = new LinkedHashMap<>(tasks);
        next.put(taskId, copy(task, TaskStatus.SUCCESS, task.attempt(), task.availableAt(), task.lease(), task.startedAt(), output, null));
        var compensations = new ArrayList<>(compensationLog);
        if (task.definition().compensationType() != null && status != WorkflowStatus.COMPENSATING) {
            compensations.add(new Compensation(task.executionKey(), task.definition(), output));
        }
        var updated = new Workflow(id, definition, status, tasks, createdAt, version, auditTrail, cursor, graphRuntime, compensations);
        if (definition.graph() != null && status != WorkflowStatus.COMPENSATING
                && graphRuntime.visits() + 1 >= definition.graph().maxVisits() && !taskId.equals(definition.graph().sink())) {
            next.put(taskId, copy(task, TaskStatus.DEAD_LETTER, task.attempt(), now, null, task.startedAt(), output, "Graph visit limit exceeded"));
            return updated.finish(next).advance(now);
        }
        if (routed == null) return updated.finish(next).advance(now);
        if (routed.active().isEmpty() && routed.waiting().isEmpty()) {
            next.replaceAll((id, execution) -> execution.status() == TaskStatus.PENDING
                    ? copy(execution, TaskStatus.SKIPPED, execution.attempt(), execution.availableAt(), null, null, Map.of(), null)
                    : execution);
            return new Workflow(id, definition, WorkflowStatus.COMPLETED, next, createdAt, version + 1, auditTrail, null, routed, compensations);
        }
        for (var node : routed.active().keySet()) {
            if (node.equals(taskId) || !graphRuntime.active().containsKey(node)) {
                next.put(node, TaskExecution.pending(next.get(node).definition(), now));
            }
        }
        String nextCursor = routed.active().size() == 1 ? routed.active().keySet().iterator().next() : null;
        return new Workflow(id, definition, WorkflowStatus.RUNNING, next, createdAt, version + 1, auditTrail, nextCursor, routed, compensations).advance(now);
    }

    public static String receipt(UUID token) {
        try {
            var bytes = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(token.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(bytes);
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    public Workflow fail(String taskId, UUID token, String error, Instant now) {
        var task = owned(taskId, token, now);
        if (error == null || error.isBlank()) throw new IllegalArgumentException("Failure reason is required");
        return replace(failed(task, error, now));
    }

    /** The application boundary adds identity and task deltas before persistence. */
    public Workflow audited(Workflow before, Actor actor, String action, String taskId, Instant now, Map<String, String> details) {
        if (this == before) return this;
        if (action.equals("CLAIMED")) {
            String receipt = details.get("receipt");
            var claimed = tasks.values().stream().filter(t -> t.active() && receipt(t.lease().token()).equals(receipt)).findFirst();
            if (claimed.isPresent()) {
                var execution = claimed.get();
                taskId = execution.definition().id();
                details = Map.of("receipt", receipt, "executionKey", execution.executionKey(), "attempt", Integer.toString(execution.attempt()));
            } else {
                action = "ADVANCED";
                actor = Actor.SYSTEM;
                details = Map.of();
            }
        }
        var events = new ArrayList<>(auditTrail);
        events.add(new AuditEvent(events.size() + 1L, now, actor, action, taskId, definition.revision(), details));
        for (var entry : tasks.entrySet()) {
            var old = before.tasks.get(entry.getKey());
            var task = entry.getValue();
            if (old == null || !old.equals(task)) {
                var delta = new LinkedHashMap<String, String>();
                delta.put("status", task.status().name());
                delta.put("attempt", Integer.toString(task.attempt()));
                delta.put("executionKey", task.executionKey());
                if (old != null) delta.put("previousStatus", old.status().name());
                if (task.error() != null) delta.put("error", task.error());
                events.add(new AuditEvent(events.size() + 1L, now, actor, "TASK_STATE", entry.getKey(), definition.revision(), delta));
            }
        }
        return new Workflow(id, definition, status, tasks, createdAt, version, events, cursor, graphRuntime, compensationLog);
    }

    public Workflow migrate(WorkflowDefinition replacement, MigrationPlan plan, Actor actor, Instant now) {
        return migrate(replacement, plan, actor, now, true);
    }

    /** Intermediate historical revisions must not complete an instance before its final target is applied. */
    Workflow migrate(WorkflowDefinition replacement, MigrationPlan plan, Actor actor, Instant now, boolean advance) {
        plan.validate(definition, replacement);
        if (!terminal() && status != WorkflowStatus.COMPENSATING && replacement.graph() != null && plan.resumeAt() == null
                && plan.nodes().entrySet().stream().anyMatch(entry -> entry.getValue().reset()
                && tasks.get(entry.getKey()).status() == TaskStatus.SUCCESS)) {
            throw new IllegalArgumentException("Resetting completed routed work requires resumeAt");
        }
        var next = new LinkedHashMap<String, TaskExecution>();
        replacement.tasks().forEach(t -> {
            var execution = TaskExecution.pending(t, now);
            next.put(t.id(), terminal() || status == WorkflowStatus.COMPENSATING ? copy(execution, TaskStatus.SKIPPED, 0, now, null, null, Map.of(), null) : execution);
        });
        for (var entry : plan.nodes().entrySet()) {
            var mapping = entry.getValue();
            if (mapping.target().isEmpty() || mapping.reset()) continue;
            var old = tasks.get(entry.getKey());
            var target = next.get(mapping.target()).definition();
            boolean retain = terminal() || status == WorkflowStatus.COMPENSATING || old.status() == TaskStatus.SUCCESS;
            next.put(target.id(), new TaskExecution(target, retain ? old.status() : TaskStatus.PENDING,
                    retain ? old.attempt() : 0, now, null, retain ? old.startedAt() : null,
                    retain ? old.output() : Map.of(), retain ? old.error() : null, old.executionKey()));
        }
        tasks.values().stream().filter(t -> t.definition().id().startsWith("compensate/")).forEach(task -> {
            var execution = status == WorkflowStatus.COMPENSATING && task.active()
                    ? new TaskExecution(task.definition(), TaskStatus.PENDING, 0, now, null, null, Map.of(), null, task.executionKey()) : task;
            next.put(task.definition().id(), execution);
        });
        String nextCursor = null;
        GraphRuntime nextRuntime = null;
        if (!terminal() && status != WorkflowStatus.COMPENSATING && replacement.graph() != null) {
            nextRuntime = graphRuntime == null ? GraphRuntime.initial(plan.resumeAt()) : graphRuntime.migrate(plan, replacement.graph());
            for (var node : nextRuntime.active().keySet()) {
                var target = next.get(node);
                boolean continuing = plan.resumeAt() == null && plan.nodes().entrySet().stream()
                        .anyMatch(e -> e.getValue().target().equals(node) && !e.getValue().reset());
                next.put(node, continuing ? new TaskExecution(target.definition(), TaskStatus.PENDING, 0, now, null, null,
                        Map.of(), null, target.executionKey()) : TaskExecution.pending(target.definition(), now));
            }
            nextCursor = nextRuntime.active().size() == 1 ? nextRuntime.active().keySet().iterator().next() : null;
        }
        if (!terminal() && status != WorkflowStatus.COMPENSATING && replacement.graph() == null) {
            boolean changed;
            do {
                changed = false;
                for (var task : next.values().toArray(TaskExecution[]::new)) {
                    if (task.status() == TaskStatus.SUCCESS && task.definition().dependencies().stream()
                            .anyMatch(dep -> next.get(dep).status() != TaskStatus.SUCCESS)) {
                        next.put(task.definition().id(), TaskExecution.pending(task.definition(), now));
                        changed = true;
                    }
                }
            } while (changed);
        }
        var migrated = new Workflow(id, replacement, terminal() || status == WorkflowStatus.COMPENSATING ? status : WorkflowStatus.CREATED,
                next, createdAt, version + 1, auditTrail, nextCursor, nextRuntime, compensationLog);
        if (advance && !terminal()) migrated = migrated.advance(now);
        var details = new LinkedHashMap<String, String>();
        details.put("fromVersion", Integer.toString(definition.revision()));
        details.put("toVersion", Integer.toString(replacement.revision()));
        plan.nodes().forEach((source, mapping) -> {
            details.put("mapping.target." + source, mapping.target());
            details.put("mapping.reset." + source, Boolean.toString(mapping.reset()));
        });
        if (plan.resumeAt() != null) details.put("resumeAt", plan.resumeAt());
        return migrated.audited(this, actor, "MIGRATED", null, now, details);
    }

    private TaskExecution failed(TaskExecution task, String error, Instant now) {
        var retry = task.definition().retryPolicy();
        boolean exhausted = task.attempt() >= retry.maxAttempts();
        return copy(task, exhausted ? TaskStatus.DEAD_LETTER : TaskStatus.RETRYING, task.attempt(),
                exhausted ? now : now.plus(retry.delayAfter(task.attempt())), null, task.startedAt(), Map.of(), error);
    }

    private TaskExecution owned(String taskId, UUID token, Instant now) {
        var task = task(taskId);
        if (terminal() || !task.active() || !task.lease().token().equals(token) || task.expired(now)) {
            throw new LeaseRejectedException("Lease is stale, expired, or not active for task " + taskId);
        }
        return task;
    }

    private TaskExecution task(String taskId) {
        var task = tasks.get(taskId);
        if (task == null) throw new IllegalArgumentException("Unknown task: " + taskId);
        return task;
    }

    private Workflow replace(TaskExecution task) {
        var next = new LinkedHashMap<>(tasks);
        next.put(task.definition().id(), task);
        return finish(next);
    }

    private Workflow finish(Map<String, TaskExecution> next) {
        if (status == WorkflowStatus.COMPENSATING) {
            var compensations = next.values().stream().filter(t -> t.definition().id().startsWith("compensate/")).toList();
            var result = compensations.stream().anyMatch(t -> t.status() == TaskStatus.DEAD_LETTER) ? WorkflowStatus.COMPENSATION_FAILED
                    : compensations.stream().allMatch(t -> t.status() == TaskStatus.SUCCESS) ? WorkflowStatus.COMPENSATED : WorkflowStatus.COMPENSATING;
            if (status == result && tasks.equals(next)) return this;
            if (result == WorkflowStatus.COMPENSATION_FAILED) next.replaceAll((key, task) -> task.active()
                    || task.status() == TaskStatus.PENDING || task.status() == TaskStatus.SCHEDULED || task.status() == TaskStatus.RETRYING
                    ? copy(task, TaskStatus.CANCELLED, task.attempt(), task.availableAt(), null, task.startedAt(), task.output(), task.error()) : task);
            return new Workflow(id, definition, result, next, createdAt, version + 1, auditTrail, cursor, graphRuntime, compensationLog);
        }
        var nextStatus = WorkflowStatus.RUNNING;
        if (next.values().stream().anyMatch(t -> t.status() == TaskStatus.DEAD_LETTER)) {
            nextStatus = WorkflowStatus.FAILED;
            next.replaceAll((id, task) -> task.status() == TaskStatus.SUCCESS || task.status() == TaskStatus.DEAD_LETTER
                    ? task : copy(task, TaskStatus.CANCELLED, task.attempt(), task.availableAt(), null, task.startedAt(), task.output(), task.error()));
        } else if (definition.graph() == null && next.values().stream().allMatch(t -> t.status() == TaskStatus.SUCCESS)) {
            nextStatus = WorkflowStatus.COMPLETED;
        }
        if (status == nextStatus && tasks.equals(next)) return this;
        if (nextStatus == WorkflowStatus.FAILED && !compensationLog.isEmpty()) {
            String previous = null;
            for (var entry : compensationLog.reversed()) {
                var input = new LinkedHashMap<String, String>();
                entry.original().input().forEach((k, v) -> input.put("input." + k, v));
                entry.output().forEach((k, v) -> input.put("output." + k, v));
                input.put("originalTaskId", entry.original().id());
                var compensation = new TaskDefinition("compensate/" + entry.executionKey(), entry.original().compensationType(),
                        previous == null ? Set.of() : Set.of(previous), input, entry.original().timeout(),
                        entry.original().retryPolicy(), Integer.MAX_VALUE, "machine");
                next.put(compensation.id(), TaskExecution.pending(compensation, createdAt));
                previous = compensation.id();
            }
            nextStatus = WorkflowStatus.COMPENSATING;
        }
        return new Workflow(id, definition, nextStatus, next, createdAt, version + 1, auditTrail, cursor, graphRuntime, compensationLog);
    }

    public boolean terminal() {
        return status == WorkflowStatus.COMPLETED || status == WorkflowStatus.FAILED || status == WorkflowStatus.CANCELLED
                || status == WorkflowStatus.COMPENSATED || status == WorkflowStatus.COMPENSATION_FAILED;
    }

    public Workflow cancel(Instant now) {
        if (terminal()) return this;
        var next = new LinkedHashMap<>(tasks);
        next.replaceAll((id, task) -> task.status() == TaskStatus.SUCCESS || task.status() == TaskStatus.DEAD_LETTER
                ? task : copy(task, TaskStatus.CANCELLED, task.attempt(), now, null, task.startedAt(), task.output(), task.error()));
        return new Workflow(id, definition, WorkflowStatus.CANCELLED, next, createdAt, version + 1, auditTrail, null, graphRuntime, compensationLog);
    }

    private static void positive(Duration duration) {
        Objects.requireNonNull(duration, "duration");
        if (duration.isNegative() || duration.isZero()) throw new IllegalArgumentException("Lease duration must be positive");
    }

    private static TaskExecution copy(TaskExecution task, TaskStatus status, int attempt, Instant available,
                                      TaskLease lease, Instant started, Map<String, String> output, String error) {
        return new TaskExecution(task.definition(), status, attempt, available, lease, started, output, error, task.executionKey());
    }
}
