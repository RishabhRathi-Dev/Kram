package io.kram.persistence;

import io.kram.engine.domain.RetryPolicy;
import io.kram.engine.domain.TaskDefinition;
import io.kram.engine.domain.Workflow;
import io.kram.engine.domain.WorkflowDefinition;
import io.kram.engine.port.out.WorkflowRepository;
import org.junit.jupiter.api.Test;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;

/** Reuse these storage semantics for every future repository implementation. */
public abstract class WorkflowRepositoryContract {
    protected abstract WorkflowRepository repository();

    @Test
    void insertNeverOverwritesExistingWorkflow() {
        var repository = repository();
        var workflow = workflow();
        assertTrue(repository.insert(workflow));
        assertFalse(repository.insert(workflow.advance(workflow.createdAt())));
        assertEquals(workflow, repository.find(workflow.id()).orElseThrow());
    }

    @Test
    void unknownIdIsEmptyAndCannotBeUpdated() {
        var repository = repository();
        var workflow = workflow().advance(Instant.now());
        assertTrue(repository.find(workflow.id()).isEmpty());
        assertFalse(repository.compareAndSet(0, workflow));
    }

    @Test
    void compareAndSetRejectsStaleVersionAndPreservesSnapshot() {
        var repository = repository();
        var workflow = workflow();
        repository.insert(workflow);
        var scheduled = workflow.advance(workflow.createdAt());
        assertTrue(repository.compareAndSet(workflow.version(), scheduled));
        var competing = workflow.claim("other", Duration.ofSeconds(30), UUID.randomUUID(), workflow.createdAt());
        assertFalse(repository.compareAndSet(workflow.version(), competing));
        assertEquals(scheduled, repository.find(workflow.id()).orElseThrow());
        assertEquals(0, workflow.version());
    }

    @Test
    void updateMustIncreaseVersion() {
        var repository = repository();
        var workflow = workflow();
        repository.insert(workflow);
        assertThrows(IllegalArgumentException.class, () -> repository.compareAndSet(workflow.version(), workflow));
    }

    @Test
    void existingAuditEventsCannotBeRemovedOrReplaced() {
        var repository = repository();
        var original = workflow();
        repository.insert(original);
        var replacement = new Workflow(original.id(), original.definition(), original.status(), original.tasks(),
                original.createdAt(), original.version() + 1, List.of(), original.cursor());
        assertThrows(IllegalArgumentException.class, () -> repository.compareAndSet(original.version(), replacement));
        assertEquals(original, repository.find(original.id()).orElseThrow());
    }

    private static Workflow workflow() {
        var task = new TaskDefinition("a", "test", Set.of(), Map.of(), Duration.ofMinutes(1), RetryPolicy.none(), 0);
        return Workflow.create(UUID.randomUUID(), new WorkflowDefinition("contract", List.of(task), 1), Instant.now());
    }
}
