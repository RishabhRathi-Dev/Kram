package io.kram.api.workflow;

import io.kram.api.dto.WorkflowView;
import io.kram.engine.domain.WorkflowDefinition;
import io.kram.engine.port.in.WorkflowOperations;
import java.util.Objects;
import java.util.UUID;

/** Inbound client adapter; an HTTP adapter can map requests onto this API. */
public final class WorkflowApi {
    private final WorkflowOperations workflows;

    public WorkflowApi(WorkflowOperations workflows) {
        this.workflows = Objects.requireNonNull(workflows);
    }

    public WorkflowView submit(WorkflowDefinition definition) {
        return WorkflowView.from(workflows.submit(definition));
    }

    public WorkflowView get(UUID workflowId) {
        return WorkflowView.from(workflows.get(workflowId));
    }
}
