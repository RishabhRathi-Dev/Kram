package io.kram.engine.port.out;

import io.kram.engine.domain.Workflow;
import io.kram.engine.domain.WorkflowSubmission;
import io.kram.engine.domain.WorkflowDefinition;
import io.kram.engine.domain.MigrationPlan;
import io.kram.engine.domain.DefinitionRevision;
import io.kram.engine.domain.Actor;
import io.kram.engine.domain.ExecutionLimits;
import io.kram.engine.domain.MigrationPreview;
import io.kram.engine.domain.PublicationMode;
import io.kram.engine.domain.WorkflowDraft;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Implementations atomically compare and replace the aggregate, retaining its audit prefix.
 * Insert registers revision 1 or requires the exact current definition. It must be
 * coordinated with publication so no instance can be submitted on a stale revision. */
public interface WorkflowRepository {
    boolean insert(Workflow workflow);
    /** Atomically bind a key to the submitting actor and original revision with the workflow insert.
     * On a duplicate return the current run, rejecting a different submitted definition. */
    default WorkflowSubmission insertOnce(Workflow workflow, String idempotencyKey) {
        throw new UnsupportedOperationException("Repository does not support idempotent submissions");
    }
    /** Atomically register revision 1 and attributable history, without instances or dispatch events.
     * Return false when the name already exists, including an identical definition. Coordinate
     * with insert and publication using the same family lock. */
    default boolean register(WorkflowDefinition definition, Actor actor, Instant now) {
        throw new UnsupportedOperationException("Repository does not support initial definition registration");
    }
    Optional<Workflow> find(UUID id);
    boolean compareAndSet(long expectedVersion, Workflow replacement);
    default boolean compareAndSet(long expectedVersion, Workflow replacement, ExecutionLimits limits) {
        if (!limits.equals(ExecutionLimits.UNLIMITED)) throw new UnsupportedOperationException("Repository must enforce global capacity atomically");
        return compareAndSet(expectedVersion, replacement);
    }

    default Optional<WorkflowDefinition> definition(String name) { return Optional.empty(); }
    /** Keyset page in Unicode codepoint name order, exclusive cursor, limit 1..1000. */
    default List<WorkflowDefinition> definitions(String after, int limit) {
        throw new UnsupportedOperationException("Repository does not support definition catalog queries");
    }
    /** Drafts are independent of released definitions, runtime instances, and outbox events. */
    default List<WorkflowDraft> drafts(UUID after, int limit) {
        throw new UnsupportedOperationException("Repository does not support draft queries");
    }
    default Optional<WorkflowDraft> draft(UUID id) {
        throw new UnsupportedOperationException("Repository does not support draft queries");
    }
    /** Insert version zero only; return false for an existing UUID. */
    default boolean insertDraft(WorkflowDraft draft) {
        throw new UnsupportedOperationException("Repository does not support drafts");
    }
    /** Atomically replace the expected version with exactly its successor, or return false. */
    default boolean updateDraft(long expectedVersion, WorkflowDraft replacement) {
        throw new UnsupportedOperationException("Repository does not support drafts");
    }
    /** Atomically delete only the expected version, or return false. */
    default boolean deleteDraft(UUID id, long expectedVersion) {
        throw new UnsupportedOperationException("Repository does not support drafts");
    }
    default List<DefinitionRevision> history(String name) { return List.of(); }

    /** Read-only, consistent family snapshot; reject a concurrently replaced previous definition. */
    default MigrationPreview preview(WorkflowDefinition previous, WorkflowDefinition next, MigrationPlan mapping, Actor actor, Instant now) {
        return preview(previous, next, mapping, PublicationMode.MIGRATE_ALL, actor, now);
    }

    default MigrationPreview preview(WorkflowDefinition previous, WorkflowDefinition next, MigrationPlan mapping, PublicationMode mode, Actor actor, Instant now) {
        throw new UnsupportedOperationException("Repository does not support migration preview");
    }

    /** Atomically publish and migrate ALL instances, including concurrent submissions/claims.
     * Validate and compute all snapshots before committing anything. */
    default boolean publish(WorkflowDefinition previous, WorkflowDefinition next, MigrationPlan mapping, Actor actor, Instant now) {
        return publish(previous, next, mapping, PublicationMode.MIGRATE_ALL, actor, now);
    }

    /** KEEP_EXISTING registers a successor for new submissions without changing existing state. */
    default boolean publish(WorkflowDefinition previous, WorkflowDefinition next, MigrationPlan mapping, PublicationMode mode, Actor actor, Instant now) {
        throw new UnsupportedOperationException("Repository does not support atomic definition publication");
    }

    /** Read a stable instance and history; targetRevision=0 resolves the latest published revision. */
    default MigrationPreview previewMigration(UUID id, int targetRevision, MigrationPlan direct, Actor actor, Instant now) {
        throw new UnsupportedOperationException("Repository does not support instance migration preview");
    }

    /** Atomically migrate to an explicit published revision, fencing stale instance versions.
     * Null direct uses saved revision mappings. Already at the target with null direct is a no-op. */
    default Workflow migrate(UUID id, long expectedVersion, int targetRevision, MigrationPlan direct, Actor actor, Instant now) {
        throw new UnsupportedOperationException("Repository does not support instance migration");
    }
}
