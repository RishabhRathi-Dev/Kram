package io.kram.engine.port.in;

import io.kram.engine.domain.Workflow;
import io.kram.engine.domain.WorkflowDefinition;
import io.kram.engine.domain.Actor;
import io.kram.engine.domain.MigrationPlan;
import io.kram.engine.domain.MigrationPreview;
import io.kram.engine.domain.PublicationMode;
import io.kram.engine.domain.DefinitionRevision;
import java.util.List;
import java.util.Set;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/** Driving port shared by client, scheduler, and worker adapters. */
public interface WorkflowOperations extends TaskOperations {
    Workflow submit(WorkflowDefinition definition);
    Workflow submit(WorkflowDefinition definition, Actor actor);
    /** Publish revision 1 without creating or scheduling a workflow instance. */
    WorkflowDefinition register(WorkflowDefinition definition, Actor actor);
    WorkflowDefinition publish(WorkflowDefinition definition, MigrationPlan mapping, Actor actor);
    WorkflowDefinition publish(WorkflowDefinition definition, MigrationPlan mapping, PublicationMode mode, Actor actor);
    /** A null mapping requests a conservative suggested mapping for review. */
    MigrationPreview preview(WorkflowDefinition definition, MigrationPlan mapping, Actor actor);
    MigrationPreview preview(WorkflowDefinition definition, MigrationPlan mapping, PublicationMode mode, Actor actor);
    /** Zero target revision resolves the latest published definition; null mapping uses saved revision plans. */
    MigrationPreview previewMigration(UUID workflowId, int targetRevision, MigrationPlan mapping, Actor actor);
    /** Apply only to the previewed instance version and an explicit published target revision. */
    Workflow migrate(UUID workflowId, long expectedVersion, int targetRevision, MigrationPlan mapping, Actor actor);
    List<DefinitionRevision> history(String name);
    Workflow get(UUID workflowId);
    Workflow tick(UUID workflowId);
    Workflow cancel(UUID workflowId, Actor actor);
    Workflow replay(UUID workflowId, Actor actor);
    Optional<TaskAssignment> claim(UUID workflowId, String workerId, Duration leaseDuration);
    Optional<TaskAssignment> claim(UUID workflowId, Actor actor, Set<String> kinds, Set<String> types, Duration leaseDuration);
    void start(UUID workflowId, String taskId, UUID leaseToken);
    void heartbeat(UUID workflowId, String taskId, UUID leaseToken, Duration leaseDuration);
    void complete(UUID workflowId, String taskId, UUID leaseToken, Map<String, String> output);
    void complete(UUID workflowId, String taskId, UUID leaseToken, Map<String, String> output, String outcome);
    void fail(UUID workflowId, String taskId, UUID leaseToken, String error);
}
