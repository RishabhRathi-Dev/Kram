package io.kram.api.task;

import io.kram.engine.domain.Actor;
import io.kram.engine.port.in.TaskAssignment;
import io.kram.engine.port.in.WorkflowOperations;
import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/** Human inbox adapter. An authenticated HTTP/UI adapter supplies the user identity. */
public final class HumanTaskApi {
    private final WorkflowOperations workflows;

    public HumanTaskApi(WorkflowOperations workflows) { this.workflows = Objects.requireNonNull(workflows); }

    public Optional<TaskAssignment> claim(UUID workflowId, String userId, Duration duration) {
        return workflows.claim(workflowId, new Actor("human", userId), Set.of("human"), Set.of(), duration);
    }

    public void start(UUID workflowId, String taskId, UUID token) { workflows.start(workflowId, taskId, token); }

    public void heartbeat(UUID workflowId, String taskId, UUID token, Duration duration) {
        workflows.heartbeat(workflowId, taskId, token, duration);
    }

    public void complete(UUID workflowId, String taskId, UUID token, Map<String, String> output, String outcome) {
        workflows.complete(workflowId, taskId, token, output, outcome);
    }
}
