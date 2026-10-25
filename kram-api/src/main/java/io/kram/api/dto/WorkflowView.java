package io.kram.api.dto;

import io.kram.engine.domain.Workflow;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

/** Public read model deliberately excludes lease tokens. */
public record WorkflowView(UUID id, String name, String status, Map<String, String> taskStatuses) {
    public WorkflowView {
        taskStatuses = Map.copyOf(taskStatuses);
    }

    public static WorkflowView from(Workflow workflow) {
        return new WorkflowView(workflow.id(), workflow.definition().name(), workflow.status().name(),
                workflow.tasks().entrySet().stream().collect(Collectors.toMap(Map.Entry::getKey, entry -> entry.getValue().status().name())));
    }
}
