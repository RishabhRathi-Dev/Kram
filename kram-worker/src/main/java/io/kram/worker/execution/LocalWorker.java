package io.kram.worker.execution;

import io.kram.engine.domain.LeaseRejectedException;
import io.kram.engine.port.in.WorkflowOperations;
import io.kram.worker.handler.TaskContext;
import io.kram.worker.handler.TaskHandler;
import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/** Synchronous development worker. Long-running handlers must call context.heartbeat().run(). */
public final class LocalWorker {
    private final WorkflowOperations operations;
    private final String id;
    private final Duration leaseDuration;
    private final Map<String, TaskHandler> handlers;

    public LocalWorker(WorkflowOperations operations, String id, Duration leaseDuration, Map<String, TaskHandler> handlers) {
        this.operations = Objects.requireNonNull(operations);
        if (id == null || id.isBlank() || leaseDuration == null || leaseDuration.isNegative() || leaseDuration.isZero()) {
            throw new IllegalArgumentException("Worker id and positive lease duration required");
        }
        this.id = id;
        this.leaseDuration = leaseDuration;
        this.handlers = Map.copyOf(handlers);
    }

    public boolean runOnce(UUID workflowId) {
        var claim = operations.claim(workflowId, id, leaseDuration);
        if (claim.isEmpty()) return false;
        var assignment = claim.get();
        String taskId = assignment.task().id();
        UUID token = assignment.lease().token();
        operations.start(workflowId, taskId, token);
        Map<String, String> output;
        try {
            var handler = handlers.get(assignment.task().type());
            if (handler == null) throw new IllegalStateException("No handler for task type: " + assignment.task().type());
            output = Map.copyOf(handler.execute(new TaskContext(assignment,
                    () -> operations.heartbeat(workflowId, taskId, token, leaseDuration))));
        } catch (LeaseRejectedException expired) {
            throw expired;
        } catch (Exception failure) {
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
            operations.fail(workflowId, taskId, token, failure.toString());
            return true;
        }
        // Reporting failures must not be mistaken for handler failures: completion can be retried.
        operations.complete(workflowId, taskId, token, output);
        return true;
    }
}
