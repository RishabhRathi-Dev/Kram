package io.kram.engine.port.in;

import io.kram.engine.domain.Workflow;
import io.kram.engine.domain.WorkflowSubmission;
import io.kram.engine.domain.WorkflowDefinition;
import io.kram.engine.domain.Actor;
import io.kram.engine.domain.MigrationPlan;
import io.kram.engine.domain.MigrationPreview;
import io.kram.engine.domain.PublicationMode;
import io.kram.engine.domain.DefinitionRevision;
import io.kram.engine.domain.WorkflowDraft;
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
    /** Repeating the same actor, key and definition returns the existing run without starting work. */
    default WorkflowSubmission submit(WorkflowDefinition definition, Actor actor, String idempotencyKey) {
        throw new UnsupportedOperationException("Idempotent submissions are not supported");
    }
    /** Publish revision 1 without creating or scheduling a workflow instance. */
    WorkflowDefinition register(WorkflowDefinition definition, Actor actor);
    /** Current definitions ordered by name in Unicode codepoint order; after is exclusive. */
    List<WorkflowDefinition> definitions(String after, int limit);
    WorkflowDefinition definition(String name);
    /** Draft UUID cursor is exclusive; pages contain at most 1..1000 records. */
    List<WorkflowDraft> drafts(UUID after, int limit);
    WorkflowDraft draft(UUID id);
    WorkflowDraft createDraft(String name, String definitionJson, String editorJson, Actor actor);
    WorkflowDraft updateDraft(UUID id, long expectedVersion, String name, String definitionJson, String editorJson, Actor actor);
    void deleteDraft(UUID id, long expectedVersion, Actor actor);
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
