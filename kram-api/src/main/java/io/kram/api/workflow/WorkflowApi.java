package io.kram.api.workflow;

import io.kram.api.dto.WorkflowView;
import io.kram.engine.domain.WorkflowDefinition;
import io.kram.engine.domain.Actor;
import io.kram.engine.domain.MigrationPlan;
import io.kram.engine.domain.DefinitionRevision;
import io.kram.engine.domain.MigrationPreview;
import io.kram.engine.domain.PublicationMode;
import java.util.List;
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

    public WorkflowView submit(WorkflowDefinition definition, Actor actor) {
        return WorkflowView.from(workflows.submit(definition, actor));
    }

    public WorkflowView submit(WorkflowDefinition definition, Actor actor, String idempotencyKey) {
        return WorkflowView.from(workflows.submit(definition, actor, idempotencyKey).workflow());
    }

    public WorkflowDefinition publish(WorkflowDefinition definition, MigrationPlan migration, Actor actor) {
        return workflows.publish(definition, migration, actor);
    }

    public WorkflowDefinition publish(WorkflowDefinition definition, MigrationPlan migration, PublicationMode mode, Actor actor) {
        return workflows.publish(definition, migration, mode, actor);
    }

    /** Preview an explicit migration, or suggest a plan when migration is null. */
    public MigrationPreview preview(WorkflowDefinition definition, MigrationPlan migration, Actor actor) {
        return workflows.preview(definition, migration, actor);
    }

    public MigrationPreview preview(WorkflowDefinition definition, MigrationPlan migration, PublicationMode mode, Actor actor) {
        return workflows.preview(definition, migration, mode, actor);
    }

    public MigrationPreview previewMigration(UUID workflowId, int targetRevision, MigrationPlan migration, Actor actor) {
        return workflows.previewMigration(workflowId, targetRevision, migration, actor);
    }

    public WorkflowView migrate(UUID workflowId, long expectedVersion, int targetRevision, MigrationPlan migration, Actor actor) {
        return WorkflowView.from(workflows.migrate(workflowId, expectedVersion, targetRevision, migration, actor));
    }

    public List<DefinitionRevision> history(String name) { return workflows.history(name); }
}
