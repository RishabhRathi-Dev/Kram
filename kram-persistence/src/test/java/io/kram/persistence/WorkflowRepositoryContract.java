package io.kram.persistence;

import io.kram.engine.domain.RetryPolicy;
import io.kram.engine.domain.TaskDefinition;
import io.kram.engine.domain.Workflow;
import io.kram.engine.domain.WorkflowDefinition;
import io.kram.engine.domain.WorkflowSubmission;
import io.kram.engine.domain.Actor;
import io.kram.engine.domain.MigrationPlan;
import io.kram.engine.domain.TaskStatus;
import io.kram.engine.domain.WorkflowGraph;
import io.kram.engine.domain.WorkflowStatus;
import io.kram.engine.domain.PublicationMode;
import io.kram.engine.domain.DefinitionRevision;
import io.kram.engine.domain.ExecutionLimits;
import io.kram.engine.application.WorkflowService;
import io.kram.engine.port.out.RuntimeRepository;
import io.kram.engine.port.out.WorkflowRepository;
import org.junit.jupiter.api.Test;
import java.time.Duration;
import java.time.Instant;
import java.time.Clock;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.ConcurrentModificationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

/** Reuse these storage semantics for every future repository implementation. */
public abstract class WorkflowRepositoryContract extends AuthoringRepositoryContract {
    protected abstract WorkflowRepository repository();

    @Test void concurrentKeyedSubmissionsProduceOneRunAndOneDispatch() throws Exception {
        var repository = (RuntimeRepository) repository();
        var created = new AtomicInteger();
        var service = new WorkflowService(repository, Clock.systemUTC(), ExecutionLimits.UNLIMITED,
                (before, after, action) -> created.incrementAndGet());
        var definition = workflow().definition();
        var start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(6)) {
            var attempts = new java.util.ArrayList<java.util.concurrent.Future<WorkflowSubmission>>();
            for (int i = 0; i < 6; i++) attempts.add(pool.submit(() -> {
                start.await();
                return service.submit(definition, Actor.SYSTEM, "order-1");
            }));
            start.countDown();
            var run = attempts.getFirst().get(10, TimeUnit.SECONDS).workflow();
            int winners = 0;
            for (var attempt : attempts) {
                var result = attempt.get(10, TimeUnit.SECONDS);
                if (result.created()) winners++;
                assertEquals(run, result.workflow());
            }
            assertEquals(1, winners);
            assertEquals(List.of(run), repository.scanActive(null, 100));
            assertEquals(1, run.auditTrail().size());
        }
        assertEquals(1, created.get());
        assertEquals(1, repository.outboxStats().pending());
        assertEquals(1, service.history(definition.name()).size());
    }

    @Test void keysAreScopedByActorAndOnlySuccessfulSubmissionsConsumeThem() {
        var repository = (RuntimeRepository) repository();
        var service = new WorkflowService(repository, Clock.systemUTC());
        var original = workflow().definition();
        var actor = new Actor("service", "orders");
        var invalid = new WorkflowDefinition(original.name(), original.tasks(), 1, 2, null);
        assertThrows(IllegalArgumentException.class, () -> service.submit(invalid, actor, "order-1"));
        var accepted = service.submit(original, actor, "order-1");
        assertTrue(accepted.created());
        var changed = new WorkflowDefinition(original.name(), original.tasks(), 2);
        var other = new WorkflowDefinition("different", original.tasks(), 1);
        assertThrows(ConcurrentModificationException.class, () -> service.submit(changed, actor, "order-1"));
        assertThrows(ConcurrentModificationException.class, () -> service.submit(other, actor, "order-1"));
        assertTrue(service.history(other.name()).isEmpty());
        assertEquals(new WorkflowSubmission(accepted.workflow(), false), service.submit(original, actor, "order-1"));
        assertTrue(service.submit(original, actor, "order-2").created());
        assertTrue(service.submit(original, new Actor("human", "orders"), "order-1").created());
        assertTrue(service.submit(original, new Actor("service", "billing"), "order-1").created());
        assertEquals(4, repository.scanActive(null, 100).size());
        assertEquals(4, repository.outboxStats().pending());
    }

    @Test void retriesMatchOriginalDefinitionAndReturnCurrentRunAfterMigrationAndCancellation() {
        var repository = (RuntimeRepository) repository();
        var service = new WorkflowService(repository, Clock.systemUTC());
        var original = workflow().definition();
        var submitted = service.submit(original, Actor.SYSTEM, "request").workflow();
        var next = new WorkflowDefinition(original.name(), original.tasks(), 1, 2, null);
        service.publish(next, new MigrationPlan(Map.of("a", MigrationPlan.Node.keep("a")), null), Actor.SYSTEM);
        var cancelled = service.cancel(submitted.id(), Actor.SYSTEM);
        var before = repository.outboxStats();
        assertEquals(2, cancelled.definition().revision());
        assertEquals(new WorkflowSubmission(cancelled, false), service.submit(original, Actor.SYSTEM, "request"));
        assertThrows(ConcurrentModificationException.class, () -> service.submit(next, Actor.SYSTEM, "request"));
        assertThrows(IllegalArgumentException.class, () -> service.submit(original, Actor.SYSTEM, "fresh"));
        assertEquals(List.of(cancelled), repository.scanWorkflows(null, 100, null, null));
        assertEquals(before, repository.outboxStats());
    }

    @Test void administrationListsTerminalRunsAndUpdatesSchedulesWithVersionChecks() {
        var repository = (RuntimeRepository) repository();
        var now = Instant.parse("2026-12-12T10:00:00Z");
        var clock = Clock.fixed(now, ZoneOffset.UTC);
        var service = new WorkflowService(repository, clock);
        var runtime = new io.kram.engine.application.RuntimeService(repository, service, (cron, zone, after) -> after.plusSeconds(60), clock);
        var first = service.submit(workflow().definition());
        var second = service.submit(first.definition());
        service.cancel(first.id(), Actor.SYSTEM);
        assertEquals(1, runtime.activeWorkflows(null, 100).size());
        assertEquals(2, runtime.workflows(null, 100, first.definition().name(), null).size());
        assertEquals(first.id(), runtime.workflows(null, 100, null, WorkflowStatus.CANCELLED).getFirst().id());
        assertTrue(runtime.workflows(null, 100, "not-the-family", null).isEmpty());
        var page = runtime.workflows(null, 1, null, null);
        assertEquals(1, runtime.workflows(page.getFirst().id(), 1, null, null).size());
        var scheduled = runtime.schedule(first.definition().name(), null, "UTC", now.plusSeconds(10), Actor.SYSTEM);
        runtime.schedule(first.definition().name(), "* * * * *", "UTC", null, Actor.SYSTEM);
        var schedules = runtime.schedules(null, 1);
        assertEquals(1, runtime.schedules(schedules.getFirst().id(), 1).size());
        var author = new Actor("human", "schedule-editor");
        var updated = runtime.updateSchedule(scheduled.id(), 0, null, "Asia/Kolkata", now.plusSeconds(30), false, author);
        assertEquals(1, updated.version()); assertEquals(author, updated.actor()); assertFalse(updated.enabled());
        assertEquals(updated, runtime.getSchedule(scheduled.id()));
        assertThrows(ConcurrentModificationException.class, () -> runtime.updateSchedule(scheduled.id(), 0, null, "UTC", now.plusSeconds(50), true, author));
        assertEquals(updated, runtime.getSchedule(scheduled.id()));
        assertThrows(IllegalArgumentException.class, () -> runtime.workflows(null, 0, null, null));
        assertThrows(IllegalArgumentException.class, () -> runtime.schedules(null, 1001));
        assertThrows(IllegalArgumentException.class, () -> runtime.updateSchedule(scheduled.id(), 1, null, "UTC", null, true, author));
        assertEquals(2, runtime.workflows(null, 100, null, null).size(), "Schedule edits must not execute workflows");
    }

    @Test
    void registrationPublishesAttributableHistoryWithoutStartingOrDispatchingWork() {
        var repository = repository();
        var runtime = (RuntimeRepository) repository;
        var definition = workflow().definition();
        var author = new Actor("human", "designer");
        var now = Instant.parse("2026-12-12T10:00:00Z");
        var observations = new AtomicInteger();
        var service = new WorkflowService(repository, Clock.fixed(now, ZoneOffset.UTC), ExecutionLimits.UNLIMITED,
                (before, after, action) -> observations.incrementAndGet());

        assertEquals(definition, service.register(definition, author));
        assertEquals(definition, repository.definition(definition.name()).orElseThrow());
        assertEquals(List.of(new DefinitionRevision(definition, null, author, now)), service.history(definition.name()));
        assertTrue(runtime.scanActive(null, 100).isEmpty());
        assertEquals(0, runtime.outboxStats().pending());
        assertTrue(runtime.leaseOutbox(100, Duration.ofSeconds(30), now).isEmpty());
        assertEquals(0, observations.get());

        var run = service.submit(definition, new Actor("human", "operator"));
        assertEquals(definition, run.definition());
        assertEquals(List.of(run), runtime.scanActive(null, 100));
        assertEquals(1, runtime.outboxStats().pending());
        assertEquals(1, observations.get());
        assertEquals(List.of(new DefinitionRevision(definition, null, author, now)), service.history(definition.name()));
    }

    @Test
    void duplicateRegistrationNeverReplacesDefinitionOrOriginalAttribution() {
        var repository = repository();
        var original = workflow().definition();
        var now = Instant.parse("2026-12-12T10:00:00Z");
        var author = new Actor("human", "first-author");
        var service = new WorkflowService(repository, Clock.fixed(now, ZoneOffset.UTC));
        service.register(original, author);
        var different = new WorkflowDefinition(original.name(), original.tasks(), original.concurrencyLimit() + 1);

        assertFalse(repository.register(original, Actor.SYSTEM, now.plusSeconds(1)));
        assertFalse(repository.register(different, Actor.SYSTEM, now.plusSeconds(1)));
        assertThrows(ConcurrentModificationException.class, () -> service.register(original, Actor.SYSTEM));
        assertThrows(ConcurrentModificationException.class, () -> service.register(different, Actor.SYSTEM));
        assertEquals(original, repository.definition(original.name()).orElseThrow());
        assertEquals(List.of(new DefinitionRevision(original, null, author, now)), repository.history(original.name()));
        assertTrue(((RuntimeRepository) repository).scanActive(null, 100).isEmpty());
        assertEquals(0, ((RuntimeRepository) repository).outboxStats().pending());
    }

    @Test
    void invalidInitialRegistrationLeavesTheRepositoryEmpty() {
        var repository = repository();
        var original = workflow().definition();
        var second = new WorkflowDefinition(original.name(), original.tasks(), 1, 2, null);
        var now = Instant.now();
        var service = new WorkflowService(repository, Clock.fixed(now, ZoneOffset.UTC));

        assertThrows(IllegalArgumentException.class, () -> repository.register(second, Actor.SYSTEM, now));
        assertThrows(IllegalArgumentException.class, () -> service.register(second, Actor.SYSTEM));
        assertThrows(NullPointerException.class, () -> repository.register(original, null, now));
        assertThrows(NullPointerException.class, () -> repository.register(original, Actor.SYSTEM, null));
        assertThrows(NullPointerException.class, () -> service.register(original, null));
        assertTrue(repository.definition(original.name()).isEmpty());
        assertTrue(repository.history(original.name()).isEmpty());
        assertTrue(((RuntimeRepository) repository).scanActive(null, 100).isEmpty());
        assertEquals(0, ((RuntimeRepository) repository).outboxStats().pending());
    }

    @Test
    void definitionOnlyRegistrationSupportsLaterRevisionPublication() {
        var repository = repository();
        var original = workflow().definition();
        var now = Instant.now();
        var service = new WorkflowService(repository, Clock.fixed(now, ZoneOffset.UTC));
        service.register(original, Actor.SYSTEM);
        var successor = new WorkflowDefinition(original.name(), original.tasks(), 2, 2, null);
        var mapping = new MigrationPlan(Map.of("a", MigrationPlan.Node.keep("a")), null);
        assertEquals(successor, service.publish(successor, mapping, PublicationMode.KEEP_EXISTING, Actor.SYSTEM));
        assertEquals(2, service.history(original.name()).size());
        assertTrue(((RuntimeRepository) repository).scanActive(null, 100).isEmpty());
        assertEquals(0, ((RuntimeRepository) repository).outboxStats().pending());
        assertThrows(IllegalArgumentException.class, () -> service.submit(original));
        assertEquals(successor, service.submit(successor).definition());
    }

    @Test
    void concurrentRegistrationsCommitExactlyOneDefinitionAndAuthor() throws Exception {
        var repository = repository();
        var original = workflow().definition();
        var different = new WorkflowDefinition(original.name(), original.tasks(), original.concurrencyLimit() + 1);
        var author = new Actor("human", "designer");
        var now = Instant.parse("2026-12-12T10:00:00Z");
        var gate = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var first = pool.submit(() -> { gate.await(); return repository.register(original, author, now); });
            var second = pool.submit(() -> { gate.await(); return repository.register(different, Actor.SYSTEM, now); });
            gate.countDown();
            boolean firstWon = first.get(10, TimeUnit.SECONDS);
            assertNotEquals(firstWon, second.get(10, TimeUnit.SECONDS));
            var winner = firstWon ? original : different;
            assertEquals(winner, repository.definition(original.name()).orElseThrow());
            assertEquals(List.of(new DefinitionRevision(winner, null, firstWon ? author : Actor.SYSTEM, now)),
                    repository.history(original.name()));
        }
        assertTrue(((RuntimeRepository) repository).scanActive(null, 100).isEmpty());
        assertEquals(0, ((RuntimeRepository) repository).outboxStats().pending());
    }

    @Test
    void concurrentRegistrationAndSubmissionOfTheSameDefinitionPreserveOneHistoryEntry() throws Exception {
        var repository = repository();
        var original = workflow();
        var author = new Actor("human", "designer");
        var now = Instant.parse("2026-12-12T10:00:00Z");
        var gate = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var registration = pool.submit(() -> { gate.await(); return repository.register(original.definition(), author, now); });
            var submission = pool.submit(() -> { gate.await(); return repository.insert(original); });
            gate.countDown();
            boolean registeredFirst = registration.get(10, TimeUnit.SECONDS);
            assertTrue(submission.get(10, TimeUnit.SECONDS));
            var history = repository.history(original.definition().name());
            assertEquals(1, history.size());
            assertEquals(registeredFirst ? author : original.auditTrail().getFirst().actor(), history.getFirst().actor());
            assertEquals(registeredFirst ? now : original.createdAt(), history.getFirst().at());
        }
        assertEquals(original, repository.find(original.id()).orElseThrow());
        assertEquals(List.of(original), ((RuntimeRepository) repository).scanActive(null, 100));
        assertEquals(1, ((RuntimeRepository) repository).outboxStats().pending());
    }

    @Test
    void concurrentDifferentSubmissionCannotBypassInitialRegistration() throws Exception {
        var repository = repository();
        var original = workflow();
        var candidate = new WorkflowDefinition(original.definition().name(), original.definition().tasks(), 2);
        var author = new Actor("human", "designer");
        var now = Instant.parse("2026-12-12T10:00:00Z");
        var gate = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var registration = pool.submit(() -> { gate.await(); return repository.register(candidate, author, now); });
            var submission = pool.submit(() -> {
                gate.await();
                try { return repository.insert(original); }
                catch (IllegalArgumentException changed) { return false; }
            });
            gate.countDown();
            boolean registeredFirst = registration.get(10, TimeUnit.SECONDS);
            assertNotEquals(registeredFirst, submission.get(10, TimeUnit.SECONDS));
            var winner = registeredFirst ? candidate : original.definition();
            assertEquals(winner, repository.definition(winner.name()).orElseThrow());
            assertEquals(List.of(new DefinitionRevision(winner, null,
                    registeredFirst ? author : original.auditTrail().getFirst().actor(),
                    registeredFirst ? now : original.createdAt())), repository.history(winner.name()));
            assertEquals(!registeredFirst, repository.find(original.id()).isPresent());
            assertEquals(registeredFirst ? List.of() : List.of(original), ((RuntimeRepository) repository).scanActive(null, 100));
            assertEquals(registeredFirst ? 0 : 1, ((RuntimeRepository) repository).outboxStats().pending());
        }
    }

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

    @Test
    void previewIncludesEveryFamilyInstanceAndNeverChangesStoredState() {
        var repository = repository();
        var original = workflow();
        var now = original.createdAt();
        var running = original.claim("worker", Duration.ofMinutes(1), UUID.randomUUID(), now);
        var completed = Workflow.create(UUID.randomUUID(), original.definition(), now).cancel(now);
        var unrelated = Workflow.create(UUID.randomUUID(), new WorkflowDefinition("unrelated", original.definition().tasks(), 1), now);
        repository.insert(running);
        repository.insert(completed);
        repository.insert(unrelated);
        var priorHistory = repository.history(original.definition().name());
        var priorOutbox = ((RuntimeRepository) repository).outboxStats();
        var next = new WorkflowDefinition(original.definition().name(), original.definition().tasks(), 1, 2, null);
        var plan = new MigrationPlan(Map.of("a", MigrationPlan.Node.keep("a")), null);

        var preview = repository.preview(original.definition(), next, plan, Actor.SYSTEM, now);

        assertTrue(preview.migratable());
        assertTrue(preview.blockers().isEmpty());
        assertEquals(2, preview.instanceCount());
        assertEquals(Set.of(running.id(), completed.id()), preview.instances().stream()
                .map(instance -> instance.workflowId()).collect(java.util.stream.Collectors.toSet()));
        var runningImpact = preview.instances().stream().filter(instance -> instance.workflowId().equals(running.id())).findFirst().orElseThrow();
        assertEquals(running.version(), runningImpact.version());
        assertTrue(runningImpact.tasks().stream().anyMatch(task -> task.source().equals("a") && task.leaseRevoked()));
        var completedImpact = preview.instances().stream().filter(instance -> instance.workflowId().equals(completed.id())).findFirst().orElseThrow();
        assertEquals(WorkflowStatus.CANCELLED, completedImpact.resultingStatus());
        assertEquals(running, repository.find(running.id()).orElseThrow());
        assertEquals(completed, repository.find(completed.id()).orElseThrow());
        assertEquals(unrelated, repository.find(unrelated.id()).orElseThrow());
        assertEquals(priorHistory, repository.history(original.definition().name()));
        assertEquals(priorOutbox, ((RuntimeRepository) repository).outboxStats());

        assertTrue(repository.publish(original.definition(), next, plan, Actor.SYSTEM, now));
        assertNull(repository.find(running.id()).orElseThrow().tasks().get("a").lease());
        assertEquals(2, repository.find(completed.id()).orElseThrow().definition().revision());
        assertEquals(1, repository.find(unrelated.id()).orElseThrow().definition().revision());
    }

    @Test
    void previewCollectsInstanceBlockersWithoutPublishingPartialChanges() {
        var repository = repository();
        var now = Instant.now();
        var review = new TaskDefinition("review", "test", Set.of(), Map.of(), Duration.ofMinutes(1), RetryPolicy.none(), 0);
        var end = new TaskDefinition("end", "test", Set.of(), Map.of(), Duration.ofMinutes(1), RetryPolicy.none(), 0);
        var definition = new WorkflowDefinition("review", List.of(review, end), 1, 1,
                new WorkflowGraph("review", "end", List.of(new WorkflowGraph.Edge("review", "default", "end"))));
        var blocked = Workflow.create(UUID.randomUUID(), definition, now);
        var token = UUID.randomUUID();
        var allowed = Workflow.create(UUID.randomUUID(), definition, now)
                .claim("worker", Duration.ofMinutes(1), token, now).start("review", token, now)
                .succeed("review", token, Map.of(), "default", now);
        repository.insert(blocked);
        repository.insert(allowed);
        var priorOutbox = ((RuntimeRepository) repository).outboxStats();
        var next = new WorkflowDefinition("review", List.of(end), 1, 2, new WorkflowGraph("end", "end", List.of()));
        var plan = new MigrationPlan(Map.of("review", MigrationPlan.Node.remove(), "end", MigrationPlan.Node.keep("end")), null);

        var preview = repository.preview(definition, next, plan, Actor.SYSTEM, now);

        assertFalse(preview.migratable());
        assertEquals(2, preview.instanceCount());
        assertFalse(preview.instances().stream().filter(instance -> instance.workflowId().equals(blocked.id())).findFirst().orElseThrow().blockers().isEmpty());
        assertTrue(preview.instances().stream().filter(instance -> instance.workflowId().equals(allowed.id())).findFirst().orElseThrow().blockers().isEmpty());
        assertEquals(blocked, repository.find(blocked.id()).orElseThrow());
        assertEquals(allowed, repository.find(allowed.id()).orElseThrow());
        assertEquals(1, repository.history("review").size());
        assertEquals(priorOutbox, ((RuntimeRepository) repository).outboxStats());

        assertThrows(IllegalArgumentException.class, () -> repository.publish(definition, next, plan, Actor.SYSTEM, now));
        assertEquals(blocked, repository.find(blocked.id()).orElseThrow());
        assertEquals(allowed, repository.find(allowed.id()).orElseThrow());
        assertEquals(priorOutbox, ((RuntimeRepository) repository).outboxStats());
        assertEquals(1, repository.history("review").size());
        assertTrue(repository.preview(definition, next, new MigrationPlan(plan.nodes(), "end"), Actor.SYSTEM, now).migratable());
    }

    @Test
    void previewRejectsStaleDefinitionAndPublicationRechecksChangesSincePreview() {
        var repository = repository();
        var original = workflow();
        repository.insert(original);
        var next = new WorkflowDefinition(original.definition().name(), original.definition().tasks(), 1, 2, null);
        var plan = new MigrationPlan(Map.of("a", MigrationPlan.Node.keep("a")), null);
        assertTrue(repository.preview(original.definition(), next, plan, Actor.SYSTEM, original.createdAt()).migratable());
        var token = UUID.randomUUID();
        var claimed = original.claim("worker", Duration.ofMinutes(1), token, original.createdAt());
        assertTrue(repository.compareAndSet(original.version(), claimed));
        assertTrue(repository.publish(original.definition(), next, plan, Actor.SYSTEM, original.createdAt()));
        var migrated = repository.find(original.id()).orElseThrow();
        assertEquals(2, migrated.definition().revision());
        assertNull(migrated.tasks().get("a").lease());
        assertEquals(TaskStatus.SCHEDULED, migrated.tasks().get("a").status());
        assertThrows(ConcurrentModificationException.class,
                () -> repository.preview(original.definition(), next, plan, Actor.SYSTEM, original.createdAt()));
        assertEquals(migrated, repository.find(original.id()).orElseThrow());
    }

    @Test
    void pinnedInstancesKeepWorkingWhileNewSubmissionsUseNewRevisionsAndCanLaterSkipVersions() {
        var repository = repository();
        var now = Instant.now();
        var service = new WorkflowService(repository, Clock.fixed(now, ZoneOffset.UTC));
        var a = new TaskDefinition("a", "test", Set.of(), Map.of(), Duration.ofMinutes(1), RetryPolicy.none(), 0);
        var b = new TaskDefinition("b", "test", Set.of("a"), Map.of(), Duration.ofMinutes(1), RetryPolicy.none(), 0);
        var v1 = new WorkflowDefinition("pinned", List.of(a, b), 1);
        var original = service.submit(v1);
        var claim = service.claim(original.id(), "old-worker", Duration.ofMinutes(1)).orElseThrow();
        var pinned = service.get(original.id());
        var oldOutbox = ((RuntimeRepository) repository).outboxStats();
        // The intermediate version removes the outstanding task. Skipping it must not complete
        // the workflow before the final version's new task has been introduced.
        var v2 = new WorkflowDefinition("pinned", List.of(a), 1, 2, null);
        var toV2 = new MigrationPlan(Map.of("a", MigrationPlan.Node.keep("a"), "b", MigrationPlan.Node.remove()), null);
        assertTrue(repository.publish(v1, v2, toV2, PublicationMode.KEEP_EXISTING, Actor.SYSTEM, now));
        assertEquals(pinned, service.get(original.id()));
        assertEquals(oldOutbox, ((RuntimeRepository) repository).outboxStats());
        assertThrows(IllegalArgumentException.class, () -> service.submit(v1));
        var shortLived = service.submit(v2);
        complete(service, shortLived.id(), "a");
        assertEquals(WorkflowStatus.COMPLETED, service.get(shortLived.id()).status());
        service.start(original.id(), "a", claim.lease().token());
        service.complete(original.id(), "a", claim.lease().token(), Map.of("result", "old-version-result"));
        assertEquals(1, service.get(original.id()).definition().revision());

        var c = new TaskDefinition("c", "test", Set.of("a"), Map.of(), Duration.ofMinutes(1), RetryPolicy.none(), 0);
        var v3 = new WorkflowDefinition("pinned", List.of(a, c), 1, 3, null);
        var toV3 = new MigrationPlan(Map.of("a", MigrationPlan.Node.keep("a")), null);
        assertTrue(repository.publish(v2, v3, toV3, PublicationMode.KEEP_EXISTING, Actor.SYSTEM, now));
        var before = service.get(original.id());
        var beforePreview = ((RuntimeRepository) repository).outboxStats();
        var preview = repository.previewMigration(original.id(), 0, null, Actor.SYSTEM, now);
        assertTrue(preview.migratable());
        assertEquals(1, preview.fromRevision());
        assertEquals(3, preview.toRevision());
        assertEquals(before, service.get(original.id()));
        assertEquals(beforePreview, ((RuntimeRepository) repository).outboxStats());

        // A newer publication must not silently change the target the consumer previewed.
        var v4 = new WorkflowDefinition("pinned", v3.tasks(), 1, 4, null);
        var toV4 = new MigrationPlan(Map.of("a", MigrationPlan.Node.keep("a"), "c", MigrationPlan.Node.keep("c")), null);
        assertTrue(repository.publish(v3, v4, toV4, PublicationMode.KEEP_EXISTING, Actor.SYSTEM, now));
        var migrated = repository.migrate(original.id(), before.version(), preview.toRevision(), null, Actor.SYSTEM, now);
        assertEquals(3, migrated.definition().revision());
        assertFalse(migrated.terminal());
        assertEquals(TaskStatus.SCHEDULED, migrated.tasks().get("c").status());
        assertEquals(Map.of("result", "old-version-result"), migrated.tasks().get("a").output());
        assertEquals(2, migrated.auditTrail().stream().filter(event -> event.action().equals("MIGRATED")).count());
        assertEquals(2, service.get(shortLived.id()).definition().revision());
        complete(service, original.id(), "c");
        assertEquals(WorkflowStatus.COMPLETED, service.get(original.id()).status());
    }

    @Test
    void instanceMigrationFencesStaleVersionsAndDoesNotWriteForNoOpOrInvalidTargets() {
        var repository = repository();
        var original = workflow();
        var now = original.createdAt();
        repository.insert(original);
        var v2 = new WorkflowDefinition(original.definition().name(), original.definition().tasks(), 1, 2, null);
        var plan = new MigrationPlan(Map.of("a", MigrationPlan.Node.keep("a")), null);
        assertTrue(repository.publish(original.definition(), v2, plan, PublicationMode.KEEP_EXISTING, Actor.SYSTEM, now));
        assertTrue(repository.previewMigration(original.id(), 2, null, Actor.SYSTEM, now).migratable());
        var claimed = original.claim("worker", Duration.ofMinutes(1), UUID.randomUUID(), now);
        assertTrue(repository.compareAndSet(original.version(), claimed));
        var beforeOutbox = ((RuntimeRepository) repository).outboxStats();
        assertThrows(ConcurrentModificationException.class, () -> repository.migrate(original.id(), original.version(), 2, null, Actor.SYSTEM, now));
        assertEquals(claimed, repository.find(original.id()).orElseThrow());
        assertEquals(beforeOutbox, ((RuntimeRepository) repository).outboxStats());
        var migrated = repository.migrate(original.id(), claimed.version(), 2, null, Actor.SYSTEM, now);
        assertNull(migrated.tasks().get("a").lease());
        var afterOutbox = ((RuntimeRepository) repository).outboxStats();
        assertEquals(migrated, repository.migrate(original.id(), migrated.version(), 2, null, Actor.SYSTEM, now));
        assertEquals(afterOutbox, ((RuntimeRepository) repository).outboxStats());
        assertThrows(IllegalArgumentException.class, () -> repository.migrate(original.id(), migrated.version(), 0, null, Actor.SYSTEM, now));
        assertThrows(IllegalArgumentException.class, () -> repository.migrate(original.id(), migrated.version(), 1, null, Actor.SYSTEM, now));
        assertThrows(java.util.NoSuchElementException.class, () -> repository.migrate(original.id(), migrated.version(), 3, null, Actor.SYSTEM, now));
        assertEquals(migrated, repository.find(original.id()).orElseThrow());
        assertEquals(afterOutbox, ((RuntimeRepository) repository).outboxStats());
    }

    @Test
    void allInstancePublicationRoutesMixedRevisionsAtomicallyAndDirectPlanCanResolveBlockedHistory() {
        var repository = repository();
        var now = Instant.now();
        var review = new TaskDefinition("review", "test", Set.of(), Map.of(), Duration.ofMinutes(1), RetryPolicy.none(), 0);
        var end = new TaskDefinition("end", "test", Set.of(), Map.of(), Duration.ofMinutes(1), RetryPolicy.none(), 0);
        var v1 = new WorkflowDefinition("mixed", List.of(review, end), 1, 1,
                new WorkflowGraph("review", "end", List.of(new WorkflowGraph.Edge("review", "default", "end"))));
        var old = Workflow.create(UUID.randomUUID(), v1, now);
        repository.insert(old);
        var v2 = new WorkflowDefinition("mixed", List.of(end), 1, 2, new WorkflowGraph("end", "end", List.of()));
        var toV2 = new MigrationPlan(Map.of("review", MigrationPlan.Node.remove(), "end", MigrationPlan.Node.keep("end")), null);
        assertTrue(repository.preview(v1, v2, toV2, PublicationMode.KEEP_EXISTING, Actor.SYSTEM, now).migratable());
        assertTrue(repository.publish(v1, v2, toV2, PublicationMode.KEEP_EXISTING, Actor.SYSTEM, now));
        var recent = Workflow.create(UUID.randomUUID(), v2, now);
        repository.insert(recent);
        var v3 = new WorkflowDefinition("mixed", v2.tasks(), 1, 3, v2.graph());
        var toV3 = new MigrationPlan(Map.of("end", MigrationPlan.Node.keep("end")), null);
        var beforeOutbox = ((RuntimeRepository) repository).outboxStats();
        assertFalse(repository.preview(v2, v3, toV3, Actor.SYSTEM, now).migratable());
        assertThrows(IllegalArgumentException.class, () -> repository.publish(v2, v3, toV3, Actor.SYSTEM, now));
        assertEquals(v2, repository.definition("mixed").orElseThrow());
        assertEquals(old, repository.find(old.id()).orElseThrow());
        assertEquals(recent, repository.find(recent.id()).orElseThrow());
        assertEquals(beforeOutbox, ((RuntimeRepository) repository).outboxStats());

        assertTrue(repository.publish(v2, v3, toV3, PublicationMode.KEEP_EXISTING, Actor.SYSTEM, now));
        var direct = new MigrationPlan(toV2.nodes(), "end");
        assertTrue(repository.previewMigration(old.id(), 3, direct, Actor.SYSTEM, now).migratable());
        var migrated = repository.migrate(old.id(), old.version(), 3, direct, Actor.SYSTEM, now);
        assertEquals(3, migrated.definition().revision());
        assertEquals("end", migrated.cursor());
        assertEquals(1, migrated.auditTrail().stream().filter(event -> event.action().equals("MIGRATED")).count());
        var v4 = new WorkflowDefinition("mixed", v3.tasks(), 1, 4, v3.graph());
        assertTrue(repository.publish(v3, v4, toV3, Actor.SYSTEM, now));
        assertEquals(4, repository.find(old.id()).orElseThrow().definition().revision());
        assertEquals(4, repository.find(recent.id()).orElseThrow().definition().revision());
    }

    @Test
    void multiVersionMigrationPreservesHistoricalCompensationAndFencesItsLease() {
        var repository = repository();
        var now = Instant.now();
        var service = new WorkflowService(repository, Clock.fixed(now, ZoneOffset.UTC));
        var charge = new TaskDefinition("charge", "charge-v1", Set.of(), Map.of("amount", "10"), Duration.ofMinutes(1), RetryPolicy.none(), 0, "machine", "refund-v1");
        var ship = new TaskDefinition("ship", "ship", Set.of("charge"), Map.of(), Duration.ofMinutes(1), RetryPolicy.none(), 0);
        var v1 = new WorkflowDefinition("undo", List.of(charge, ship), 1);
        var workflow = service.submit(v1);
        complete(service, workflow.id(), "charge");
        var shipment = service.claim(workflow.id(), "worker", Duration.ofMinutes(1)).orElseThrow();
        service.fail(workflow.id(), "ship", shipment.lease().token(), "Cannot ship");
        var undo = service.claim(workflow.id(), "worker", Duration.ofMinutes(1)).orElseThrow();
        assertEquals("refund-v1", undo.task().type());
        var before = service.get(workflow.id());
        assertEquals(WorkflowStatus.COMPENSATING, before.status());
        var changedCharge = new TaskDefinition("charge", "charge-v2", Set.of(), Map.of("amount", "20"), Duration.ofMinutes(1), RetryPolicy.none(), 0, "machine", "refund-v2");
        var v2 = new WorkflowDefinition("undo", List.of(changedCharge, ship), 1, 2, null);
        var plan = new MigrationPlan(Map.of("charge", MigrationPlan.Node.keep("charge"), "ship", MigrationPlan.Node.keep("ship")), null);
        assertTrue(repository.publish(v1, v2, plan, PublicationMode.KEEP_EXISTING, Actor.SYSTEM, now));
        var extra = new TaskDefinition("notify", "notify", Set.of("ship"), Map.of(), Duration.ofMinutes(1), RetryPolicy.none(), 0);
        var v3 = new WorkflowDefinition("undo", List.of(changedCharge, ship, extra), 1, 3, null);
        assertTrue(repository.publish(v2, v3, plan, PublicationMode.KEEP_EXISTING, Actor.SYSTEM, now));
        var preview = repository.previewMigration(workflow.id(), 0, null, Actor.SYSTEM, now);
        assertTrue(preview.migratable());
        var migrated = repository.migrate(workflow.id(), before.version(), preview.toRevision(), null, Actor.SYSTEM, now);
        assertEquals(WorkflowStatus.COMPENSATING, migrated.status());
        assertEquals(before.compensationLog(), migrated.compensationLog());
        assertEquals(TaskStatus.SKIPPED, migrated.tasks().get("notify").status());
        var retainedUndo = migrated.tasks().get(undo.task().id());
        assertEquals(undo.task(), retainedUndo.definition());
        assertEquals(undo.executionKey(), retainedUndo.executionKey());
        assertNull(retainedUndo.lease());
        assertThrows(io.kram.engine.domain.LeaseRejectedException.class,
                () -> service.complete(workflow.id(), undo.task().id(), undo.lease().token(), Map.of()));
        complete(service, workflow.id(), undo.task().id());
        assertEquals(WorkflowStatus.COMPENSATED, service.get(workflow.id()).status());
    }

    private static void complete(WorkflowService service, UUID id, String task) {
        var claim = service.claim(id, "worker", Duration.ofMinutes(1)).orElseThrow();
        assertEquals(task, claim.task().id());
        service.start(id, task, claim.lease().token());
        service.complete(id, task, claim.lease().token(), Map.of());
    }

    private static Workflow workflow() {
        var task = new TaskDefinition("a", "test", Set.of(), Map.of(), Duration.ofMinutes(1), RetryPolicy.none(), 0);
        return Workflow.create(UUID.randomUUID(), new WorkflowDefinition("contract", List.of(task), 1), Instant.now());
    }

    @Test
    void claimsSkipFullHandlerTypesWithoutBypassingWorkerLimitsOrCapabilities() {
        var repository = (RuntimeRepository) repository();
        var clock = Clock.fixed(Instant.parse("2026-12-12T10:00:00Z"), ZoneOffset.UTC);
        var service = new WorkflowService(repository, clock, new ExecutionLimits(1, Map.of("slow", 1)),
                io.kram.engine.port.out.WorkflowObserver.NONE);
        var lease = Duration.ofMinutes(1);
        var slow = new TaskDefinition("a", "slow", Set.of(), Map.of(), lease, RetryPolicy.none(), 10);
        var first = service.submit(new WorkflowDefinition("occupy-slot", List.of(slow), 1));
        var held = service.claim(first.id(), "busy", lease).orElseThrow();
        var run = service.submit(new WorkflowDefinition("parallel", List.of(slow,
                new TaskDefinition("b", "review", Set.of(), Map.of(), lease, RetryPolicy.none(), 9, "human"),
                new TaskDefinition("c", "other", Set.of(), Map.of(), lease, RetryPolicy.none(), 5),
                new TaskDefinition("d", "fast", Set.of(), Map.of(), lease, RetryPolicy.none(), 1),
                new TaskDefinition("e", "preferred", Set.of(), Map.of(), lease, RetryPolicy.none(), 8)), 5));
        var worker = new Actor("machine", "filtered");
        var before = repository.outboxStats();
        assertTrue(service.claim(run.id(), "busy", lease).isEmpty());
        assertTrue(service.claim(run.id(), worker, Set.of("machine"), Set.of("slow"), lease).isEmpty());
        assertEquals(run, service.get(run.id()));
        assertEquals(before, repository.outboxStats());

        assertEquals("e", service.claim(run.id(), "wildcard", lease).orElseThrow().task().id());
        assertEquals("d", service.claim(run.id(), worker, Set.of("machine"), Set.of("slow", "fast"), lease).orElseThrow().task().id());
        var state = service.get(run.id());
        assertEquals(0, state.tasks().get("a").attempt());
        assertEquals(TaskStatus.SCHEDULED, state.tasks().get("a").status());
        assertEquals(2, state.auditTrail().stream().filter(event -> event.action().equals("CLAIMED")).count());
        assertEquals(before.pending() + 2, repository.outboxStats().pending());

        service.start(first.id(), "a", held.lease().token());
        service.complete(first.id(), "a", held.lease().token(), Map.of());
        assertEquals("a", service.claim(run.id(), "busy", lease).orElseThrow().task().id());
    }
}
