package io.kram.engine.port.in;

import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/** Narrow driving port usable by both local and remote worker adapters. */
public interface TaskOperations {
    Optional<TaskAssignment> claim(UUID workflowId, String workerId, Duration leaseDuration);
    void start(UUID workflowId, String taskId, UUID token);
    void heartbeat(UUID workflowId, String taskId, UUID token, Duration duration);
    void complete(UUID workflowId, String taskId, UUID token, Map<String, String> output, String outcome);
    void fail(UUID workflowId, String taskId, UUID token, String error);
}
