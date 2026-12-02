package io.kram.engine.port.in;

import io.kram.engine.domain.Actor;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/** Task commands for an identity established by a trusted inbound adapter. */
public interface AuthenticatedTaskOperations {
    Optional<TaskAssignment> claim(UUID workflowId, Actor actor, long generation, Duration lease);
    void start(UUID workflowId, String taskId, UUID token, Actor actor, long generation);
    void heartbeat(UUID workflowId, String taskId, UUID token, Actor actor, long generation, Duration lease);
    void complete(UUID workflowId, String taskId, UUID token, Actor actor, long generation, Map<String, String> output, String outcome);
    void fail(UUID workflowId, String taskId, UUID token, Actor actor, long generation, String error);
}
