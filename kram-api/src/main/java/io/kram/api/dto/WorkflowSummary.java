package io.kram.api.dto;

import io.kram.engine.domain.Workflow;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

/** Transport summary: audit outputs require their separate audit:read scope. */
public record WorkflowSummary(UUID id, String name, String status, int definitionVersion, Map<String, String> taskStatuses) {
    public WorkflowSummary { taskStatuses = Map.copyOf(taskStatuses); }
    public static WorkflowSummary from(Workflow workflow) {
        return new WorkflowSummary(workflow.id(), workflow.definition().name(), workflow.status().name(), workflow.definition().revision(),
                workflow.tasks().entrySet().stream().collect(Collectors.toMap(Map.Entry::getKey, entry -> entry.getValue().status().name())));
    }
}
