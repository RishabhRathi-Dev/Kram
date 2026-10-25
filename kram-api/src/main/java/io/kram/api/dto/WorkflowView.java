package io.kram.api.dto;

import io.kram.engine.domain.Workflow;
import io.kram.engine.domain.AuditEvent;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

/** Public read model deliberately excludes lease tokens. */
public record WorkflowView(UUID id, String name, String status, Map<String, String> taskStatuses,
                           int definitionVersion, List<AuditEvent> auditTrail) {
    public WorkflowView {
        taskStatuses = Map.copyOf(taskStatuses);
        auditTrail = List.copyOf(auditTrail);
    }

    public static WorkflowView from(Workflow workflow) {
        return new WorkflowView(workflow.id(), workflow.definition().name(), workflow.status().name(),
                workflow.tasks().entrySet().stream().collect(Collectors.toMap(Map.Entry::getKey, entry -> entry.getValue().status().name())),
                workflow.definition().revision(), workflow.auditTrail());
    }
}
