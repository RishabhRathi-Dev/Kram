package io.kram.worker.execution;

import io.kram.engine.domain.LeaseRejectedException;
import io.kram.engine.port.in.TaskOperations;
import io.kram.worker.handler.TaskContext;
import io.kram.worker.handler.TaskHandler;
import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/** Synchronous development worker. Long-running handlers must call context.heartbeat().run(). */
public final class LocalWorker implements AutoCloseable {
    private final TaskOperations operations;
    private final String id;
    private final Duration leaseDuration;
    private final Map<String, TaskHandler> handlers;
    private final java.util.concurrent.ScheduledExecutorService heartbeats;

    public LocalWorker(TaskOperations operations, String id, Duration leaseDuration, Map<String, TaskHandler> handlers) {
        this(operations, id, leaseDuration, handlers, false);
    }
    public LocalWorker(TaskOperations operations, String id, Duration leaseDuration, Map<String, TaskHandler> handlers, boolean autoHeartbeat) {
        this.operations = Objects.requireNonNull(operations);
        if (id == null || id.isBlank() || leaseDuration == null || leaseDuration.isNegative() || leaseDuration.isZero()) {
            throw new IllegalArgumentException("Worker id and positive lease duration required");
        }
        this.id = id;
        this.leaseDuration = leaseDuration;
        this.handlers = Map.copyOf(handlers);
        this.heartbeats = autoHeartbeat ? java.util.concurrent.Executors.newSingleThreadScheduledExecutor(Thread.ofVirtual().factory()) : null;
    }

    public boolean runOnce(UUID workflowId) {
        var claim = operations.claim(workflowId, id, leaseDuration);
        if (claim.isEmpty()) return false;
        var assignment = claim.get();
        String taskId = assignment.task().id();
        UUID token = assignment.lease().token();
        operations.start(workflowId, taskId, token);
        var heartbeatFailure = new java.util.concurrent.atomic.AtomicReference<RuntimeException>();
        Runnable renew = () -> {
            try { operations.heartbeat(workflowId, taskId, token, leaseDuration); }
            catch (RuntimeException failure) { heartbeatFailure.compareAndSet(null, failure); }
        };
        long interval = Math.max(10, leaseDuration.toMillis() / 3);
        var heartbeat = heartbeats == null ? null : heartbeats.scheduleAtFixedRate(
                renew, interval, interval, java.util.concurrent.TimeUnit.MILLISECONDS);
        Map<String, String> output;
        String outcome;
        try {
            var handler = handlers.get(assignment.task().type());
            if (handler == null) throw new IllegalStateException("No handler for task type: " + assignment.task().type());
            output = Map.copyOf(handler.execute(new TaskContext(assignment, () -> {
                renew.run();
                if (heartbeatFailure.get() != null) throw heartbeatFailure.get();
            })));
            outcome = Objects.requireNonNull(handler.outcome(output), "Handler outcome");
        } catch (LeaseRejectedException expired) {
            throw expired;
        } catch (Exception failure) {
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
            // A lost renewal response leaves ownership uncertain. Let lease recovery decide.
            if (heartbeatFailure.get() != null) throw heartbeatFailure.get();
            operations.fail(workflowId, taskId, token, failure.toString());
            return true;
        } finally { if (heartbeat != null) heartbeat.cancel(false); }
        if (heartbeatFailure.get() != null) throw heartbeatFailure.get();
        // Reporting failures must not be mistaken for handler failures: completion can be retried.
        operations.complete(workflowId, taskId, token, output, outcome);
        return true;
    }
    @Override public void close() { if (heartbeats != null) heartbeats.shutdownNow(); }
}
