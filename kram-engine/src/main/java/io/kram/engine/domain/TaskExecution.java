package io.kram.engine.domain;

import java.time.Instant;
import java.util.Map;

public record TaskExecution(TaskDefinition definition, TaskStatus status, int attempt,
                            Instant availableAt, TaskLease lease, Instant startedAt,
                            Map<String, String> output, String error, String executionKey) {
    public TaskExecution {
        output = Map.copyOf(output);
    }

    public static TaskExecution pending(TaskDefinition task, Instant now) {
        return new TaskExecution(task, TaskStatus.PENDING, 0, now, null, null, Map.of(), null, java.util.UUID.randomUUID().toString());
    }


    public boolean active() {
        return status == TaskStatus.LEASED || status == TaskStatus.RUNNING;
    }

    public boolean expired(Instant now) {
        return active() && (!now.isBefore(lease.expiresAt())
                || (startedAt != null && !now.isBefore(startedAt.plus(definition.timeout()))));
    }
}
