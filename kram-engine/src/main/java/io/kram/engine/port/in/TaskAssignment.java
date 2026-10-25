package io.kram.engine.port.in;

import io.kram.engine.domain.TaskDefinition;
import io.kram.engine.domain.TaskLease;
import java.util.UUID;

public record TaskAssignment(UUID workflowId, TaskDefinition task, int attempt, TaskLease lease, String executionKey) {
    public TaskAssignment(UUID workflowId, TaskDefinition task, int attempt, TaskLease lease) {
        this(workflowId, task, attempt, lease, task.id());
    }
    /** Stable across retries; handlers must use this when deduplicating external side effects. */
    public String idempotencyKey() {
        return workflowId + "/" + executionKey;
    }
}
