package io.kram.server;

import io.kram.engine.application.WorkflowService;
import io.kram.engine.domain.LeaseRejectedException;
import io.kram.engine.domain.RetryPolicy;
import io.kram.engine.domain.TaskDefinition;
import io.kram.engine.domain.TaskStatus;
import io.kram.engine.domain.Workflow;
import io.kram.engine.domain.WorkflowDefinition;
import io.kram.engine.domain.WorkflowStatus;
import io.kram.engine.port.out.WorkflowRepository;
import io.kram.persistence.memory.InMemoryWorkflowRepository;
import org.junit.jupiter.api.Test;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ConcurrentModificationException;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

class RecoveryIT {
    private static final Instant NOW = Instant.parse("2026-10-25T00:00:00Z");

    @Test
    void expiredWorkerIsReplacedAfterBackoffAndItsResultIsFenced() {
        var repository = new InMemoryWorkflowRepository();
        var first = service(repository, NOW);
        var workflow = first.submit(definition());
        var abandoned = first.claim(workflow.id(), "lost-worker", Duration.ofSeconds(10)).orElseThrow();
        first.start(workflow.id(), "task", abandoned.lease().token());
        var recovery = service(repository, NOW.plusSeconds(10));
        assertEquals(TaskStatus.RETRYING, recovery.tick(workflow.id()).tasks().get("task").status());
        assertTrue(recovery.claim(workflow.id(), "new-worker", Duration.ofSeconds(10)).isEmpty());
        var replacement = service(repository, NOW.plusSeconds(12));
        var assignment = replacement.claim(workflow.id(), "new-worker", Duration.ofSeconds(10)).orElseThrow();
        assertEquals(2, assignment.attempt());
        assertEquals(abandoned.idempotencyKey(), assignment.idempotencyKey());
        assertThrows(LeaseRejectedException.class,
                () -> replacement.complete(workflow.id(), "task", abandoned.lease().token(), Map.of()));
        replacement.start(workflow.id(), "task", assignment.lease().token());
        replacement.complete(workflow.id(), "task", assignment.lease().token(), Map.of("result", "recovered"));
        replacement.complete(workflow.id(), "task", assignment.lease().token(), Map.of("result", "duplicate"));
        assertEquals(WorkflowStatus.COMPLETED, replacement.get(workflow.id()).status());
        assertEquals("recovered", replacement.get(workflow.id()).tasks().get("task").output().get("result"));
    }

    @Test
    void retriesConflictingUpdatesButBoundsPersistentContention() {
        var repository = new ConflictingRepository(2);
        var engine = service(repository, NOW);
        var workflow = engine.submit(definition());
        assertTrue(engine.claim(workflow.id(), "worker", Duration.ofSeconds(10)).isPresent());
        assertEquals(3, repository.updates.get());
        var busyRepository = new ConflictingRepository(Integer.MAX_VALUE);
        var busy = service(busyRepository, NOW);
        var busyWorkflow = busy.submit(definition());
        assertThrows(ConcurrentModificationException.class, () -> busy.tick(busyWorkflow.id()));
        assertEquals(64, busyRepository.updates.get());
        assertEquals(WorkflowStatus.CREATED, busy.get(busyWorkflow.id()).status());
    }

    private static WorkflowService service(WorkflowRepository repository, Instant now) {
        return new WorkflowService(repository, Clock.fixed(now, ZoneOffset.UTC));
    }

    private static WorkflowDefinition definition() {
        var retry = new RetryPolicy(2, Duration.ofSeconds(2), 2, Duration.ofSeconds(10));
        var task = new TaskDefinition("task", "test", Set.of(), Map.of(), Duration.ofMinutes(1), retry, 0);
        return new WorkflowDefinition("recovery", List.of(task), 1);
    }

    private static final class ConflictingRepository implements WorkflowRepository {
        private final WorkflowRepository delegate = new InMemoryWorkflowRepository();
        private final AtomicInteger updates = new AtomicInteger();
        private final int failures;
        private ConflictingRepository(int failures) { this.failures = failures; }
        @Override public boolean insert(Workflow workflow) { return delegate.insert(workflow); }
        @Override public Optional<Workflow> find(UUID id) { return delegate.find(id); }
        @Override public boolean compareAndSet(long version, Workflow replacement) {
            return updates.incrementAndGet() > failures && delegate.compareAndSet(version, replacement);
        }
    }
}
