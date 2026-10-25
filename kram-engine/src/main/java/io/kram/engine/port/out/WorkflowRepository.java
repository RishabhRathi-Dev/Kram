package io.kram.engine.port.out;

import io.kram.engine.domain.Workflow;
import io.kram.engine.domain.WorkflowDefinition;
import io.kram.engine.domain.MigrationPlan;
import io.kram.engine.domain.DefinitionRevision;
import io.kram.engine.domain.Actor;
import io.kram.engine.domain.ExecutionLimits;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Implementations atomically compare and replace the aggregate, retaining its audit prefix.
 * Insert registers revision 1 or requires the exact current definition. It must be
 * coordinated with publication so no instance can be submitted on a stale revision. */
public interface WorkflowRepository {
    boolean insert(Workflow workflow);
    Optional<Workflow> find(UUID id);
    boolean compareAndSet(long expectedVersion, Workflow replacement);
    default boolean compareAndSet(long expectedVersion, Workflow replacement, ExecutionLimits limits) {
        if (!limits.equals(ExecutionLimits.UNLIMITED)) throw new UnsupportedOperationException("Repository must enforce global capacity atomically");
        return compareAndSet(expectedVersion, replacement);
    }

    default Optional<WorkflowDefinition> definition(String name) { return Optional.empty(); }
    default List<DefinitionRevision> history(String name) { return List.of(); }

    /** Atomically publish and migrate ALL instances, including concurrent submissions/claims.
     * Validate and compute all snapshots before committing anything. */
    default boolean publish(WorkflowDefinition previous, WorkflowDefinition next, MigrationPlan mapping, Actor actor, Instant now) {
        throw new UnsupportedOperationException("Repository does not support atomic definition publication");
    }
}
