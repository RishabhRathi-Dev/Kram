package io.kram.engine.port.in;

import io.kram.engine.domain.Workflow;
import io.kram.engine.domain.WorkflowDefinition;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/** Driving port shared by client, scheduler, and worker adapters. */
public interface WorkflowOperations {
    Workflow submit(WorkflowDefinition definition);
    Workflow get(UUID workflowId);
    Workflow tick(UUID workflowId);
    Optional<TaskAssignment> claim(UUID workflowId, String workerId, Duration leaseDuration);
    void start(UUID workflowId, String taskId, UUID leaseToken);
    void heartbeat(UUID workflowId, String taskId, UUID leaseToken, Duration leaseDuration);
    void complete(UUID workflowId, String taskId, UUID leaseToken, Map<String, String> output);
    void fail(UUID workflowId, String taskId, UUID leaseToken, String error);
}
