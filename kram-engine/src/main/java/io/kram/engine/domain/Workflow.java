package io.kram.engine.domain;

import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/** Immutable aggregate: every transition can be persisted with optimistic concurrency. */
public record Workflow(UUID id, WorkflowDefinition definition, WorkflowStatus status,
                       Map<String, TaskExecution> tasks, Instant createdAt, long version) {
    public Workflow {
        tasks = Map.copyOf(tasks);
    }

    public static Workflow create(UUID id, WorkflowDefinition definition, Instant now) {
        var tasks = new LinkedHashMap<String, TaskExecution>();
        definition.tasks().forEach(task -> tasks.put(task.id(), TaskExecution.pending(task, now)));
        return new Workflow(id, definition, WorkflowStatus.CREATED, tasks, now, 0);
    }

    public Workflow advance(Instant now) {
        if (terminal()) return this;
        var next = new LinkedHashMap<>(tasks);
        for (var task : tasks.values()) {
            if (task.expired(now)) next.put(task.definition().id(), failed(task, "Lease or execution timeout", now));
        }
        if (next.values().stream().anyMatch(t -> t.status() == TaskStatus.DEAD_LETTER)) return finish(next);
        for (var task : next.values().toArray(TaskExecution[]::new)) {
            if ((task.status() == TaskStatus.PENDING || task.status() == TaskStatus.RETRYING)
                    && !now.isBefore(task.availableAt())
                    && task.definition().dependencies().stream().allMatch(dep -> next.get(dep).status() == TaskStatus.SUCCESS)) {
                next.put(task.definition().id(), copy(task, TaskStatus.SCHEDULED, task.attempt(), task.availableAt(), null, null, Map.of(), task.error()));
            }
        }
        return finish(next);
    }

    public Workflow claim(String workerId, Duration leaseDuration, UUID token, Instant now) {
        positive(leaseDuration);
        if (workerId == null || workerId.isBlank()) throw new IllegalArgumentException("Worker id is required");
        var ready = advance(now);
        if (ready.terminal() || ready.tasks.values().stream().filter(TaskExecution::active).count() >= definition.concurrencyLimit()) return ready;
        var candidate = ready.tasks.values().stream().filter(t -> t.status() == TaskStatus.SCHEDULED)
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
        var task = task(taskId);
        if (task.status() == TaskStatus.SUCCESS && task.lease().token().equals(token)) return this;
        task = owned(taskId, token, now);
        if (task.status() != TaskStatus.RUNNING) throw new IllegalStateException("Task has not started");
        return replace(copy(task, TaskStatus.SUCCESS, task.attempt(), task.availableAt(), task.lease(), task.startedAt(), output, null)).advance(now);
    }

    public Workflow fail(String taskId, UUID token, String error, Instant now) {
        var task = owned(taskId, token, now);
        if (error == null || error.isBlank()) throw new IllegalArgumentException("Failure reason is required");
        return replace(failed(task, error, now));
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
        var nextStatus = WorkflowStatus.RUNNING;
        if (next.values().stream().anyMatch(t -> t.status() == TaskStatus.DEAD_LETTER)) {
            nextStatus = WorkflowStatus.FAILED;
            next.replaceAll((id, task) -> task.status() == TaskStatus.SUCCESS || task.status() == TaskStatus.DEAD_LETTER
                    ? task : copy(task, TaskStatus.CANCELLED, task.attempt(), task.availableAt(), null, task.startedAt(), task.output(), task.error()));
        } else if (next.values().stream().allMatch(t -> t.status() == TaskStatus.SUCCESS)) {
            nextStatus = WorkflowStatus.COMPLETED;
        }
        if (status == nextStatus && tasks.equals(next)) return this;
        return new Workflow(id, definition, nextStatus, next, createdAt, version + 1);
    }

    private boolean terminal() {
        return status == WorkflowStatus.COMPLETED || status == WorkflowStatus.FAILED;
    }

    private static void positive(Duration duration) {
        Objects.requireNonNull(duration, "duration");
        if (duration.isNegative() || duration.isZero()) throw new IllegalArgumentException("Lease duration must be positive");
    }

    private static TaskExecution copy(TaskExecution task, TaskStatus status, int attempt, Instant available,
                                      TaskLease lease, Instant started, Map<String, String> output, String error) {
        return new TaskExecution(task.definition(), status, attempt, available, lease, started, output, error);
    }
}
