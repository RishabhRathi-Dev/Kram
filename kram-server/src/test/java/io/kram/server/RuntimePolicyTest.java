package io.kram.server;

import io.kram.engine.application.RuntimeService;
import io.kram.engine.application.WorkflowService;
import io.kram.engine.domain.*;
import io.kram.engine.port.in.RuntimeOperations;
import io.kram.persistence.memory.InMemoryWorkflowRepository;
import org.junit.jupiter.api.Test;
import java.time.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

/** Exercise policy through input ports with no HTTP server or broker. */
class RuntimePolicyTest {
    private final MutableClock clock = new MutableClock();
    private final InMemoryWorkflowRepository repository = new InMemoryWorkflowRepository();
    private final WorkflowService workflows = new WorkflowService(repository, clock);
    private final RuntimeOperations runtime = new RuntimeService(repository, workflows, (cron, zone, after) -> after.plusSeconds(60), clock);
    private final Actor worker = new Actor("worker", "worker-1");
    private final Actor human = new Actor("human", "reviewer");

    @Test void taskOwnershipIsEnforcedForEveryCommandThroughTheInputPort() {
        var id = submit("human");
        var assignment = runtime.claim(id, human, 0, Duration.ofMinutes(1)).orElseThrow();
        var token = assignment.lease().token();
        var original = workflows.get(id);
        for (var stranger : List.of(new Actor("human", "stranger"), new Actor("worker", human.id()))) {
            assertThrows(TaskAccessDeniedException.class, () -> runtime.start(id, "task", token, stranger, 0));
            assertThrows(TaskAccessDeniedException.class, () -> runtime.heartbeat(id, "task", token, stranger, 0, Duration.ofSeconds(10)));
            assertThrows(TaskAccessDeniedException.class, () -> runtime.complete(id, "task", token, stranger, 0, Map.of(), "default"));
            assertThrows(TaskAccessDeniedException.class, () -> runtime.fail(id, "task", token, stranger, 0, "failed"));
        }
        assertThrows(TaskAccessDeniedException.class, () -> runtime.start(id, "task", UUID.randomUUID(), human, 0));
        assertEquals(original, workflows.get(id), "Rejected commands must not change state or audit");
        runtime.start(id, "task", token, human, 0);
        runtime.heartbeat(id, "task", token, human, 0, Duration.ofMinutes(2));
        runtime.complete(id, "task", token, human, 0, Map.of("approved", "yes"), "default");
        assertEquals(WorkflowStatus.COMPLETED, workflows.get(id).status());
    }

    @Test void workerMembershipBoundsBothClaimsAndTaskHeartbeats() {
        var id = submit("machine");
        var registration = runtime.register(worker.id(), Set.of("machine"), Set.of("echo"), Duration.ofSeconds(30));
        var assignment = runtime.claim(id, worker, registration.generation(), Duration.ofMinutes(5)).orElseThrow();
        assertEquals(registration.expiresAt(), assignment.lease().expiresAt());
        runtime.start(id, "task", assignment.lease().token(), worker, registration.generation());
        clock.now = clock.now.plusSeconds(10);
        runtime.heartbeatWorker(worker.id(), registration.generation(), Duration.ofSeconds(40));
        runtime.heartbeat(id, "task", assignment.lease().token(), worker, registration.generation(), Duration.ofMinutes(5));
        assertEquals(clock.now.plusSeconds(40), workflows.get(id).tasks().get("task").lease().expiresAt());
    }

    @Test void reregisteringFencesCommandsFromThePreviousWorkerGeneration() {
        var id = submit("machine");
        var first = runtime.register(worker.id(), Set.of("machine"), Set.of(), Duration.ofMinutes(1));
        var token = runtime.claim(id, worker, first.generation(), Duration.ofSeconds(30)).orElseThrow().lease().token();
        var second = runtime.register(worker.id(), Set.of("machine"), Set.of(), Duration.ofMinutes(1));
        var original = workflows.get(id);
        assertThrows(LeaseRejectedException.class, () -> runtime.claim(id, worker, first.generation(), Duration.ofSeconds(10)));
        assertThrows(LeaseRejectedException.class, () -> runtime.start(id, "task", token, worker, first.generation()));
        assertThrows(LeaseRejectedException.class, () -> runtime.heartbeat(id, "task", token, worker, first.generation(), Duration.ofSeconds(10)));
        assertThrows(LeaseRejectedException.class, () -> runtime.complete(id, "task", token, worker, first.generation(), Map.of(), "default"));
        assertThrows(LeaseRejectedException.class, () -> runtime.fail(id, "task", token, worker, first.generation(), "failed"));
        assertEquals(original, workflows.get(id));
        runtime.start(id, "task", token, worker, second.generation());
    }

    @Test void expiredMembershipRejectsCommandsWithoutMutatingTheWorkflow() {
        var id = submit("machine");
        var registration = runtime.register(worker.id(), Set.of("machine"), Set.of(), Duration.ofSeconds(30));
        var token = runtime.claim(id, worker, registration.generation(), Duration.ofSeconds(30)).orElseThrow().lease().token();
        var original = workflows.get(id);
        clock.now = registration.expiresAt();
        assertThrows(LeaseRejectedException.class, () -> runtime.start(id, "task", token, worker, registration.generation()));
        assertThrows(LeaseRejectedException.class, () -> runtime.heartbeatWorker(worker.id(), registration.generation(), Duration.ofMinutes(1)));
        assertEquals(original, workflows.get(id));
    }

    @Test void registeredWorkersCannotAdvertiseHumanTasksThroughTheInputPort() {
        assertThrows(TaskAccessDeniedException.class, () -> runtime.register(worker.id(), Set.of("human", "machine"), Set.of(), Duration.ofMinutes(1)));
        assertTrue(runtime.workers().isEmpty());
    }

    @Test void completionRetrySurvivesMembershipExpiryButRequiresTheFullClaimIdentity() {
        var id = submit("machine");
        var registration = runtime.register(worker.id(), Set.of("machine"), Set.of(), Duration.ofMinutes(1));
        var token = runtime.claim(id, worker, registration.generation(), Duration.ofSeconds(30)).orElseThrow().lease().token();
        runtime.start(id, "task", token, worker, registration.generation());
        runtime.complete(id, "task", token, worker, registration.generation(), Map.of("result", "first"), "default");
        var completed = workflows.get(id);
        clock.now = registration.expiresAt();
        runtime.complete(id, "task", token, worker, registration.generation(), Map.of("result", "duplicate"), "default");
        assertEquals(completed, workflows.get(id));
        assertThrows(TaskAccessDeniedException.class, () -> runtime.complete(id, "task", token, new Actor("human", worker.id()), 0, Map.of(), "default"));
        assertThrows(TaskAccessDeniedException.class, () -> runtime.complete(id, "task", token, new Actor("worker", "other"), 0, Map.of(), "default"));
    }

    @Test void serviceActorsRetainTheirIdentityThroughoutRegisteredExecution() {
        var actor = new Actor("service", "service-1");
        var id = submit("machine");
        var registration = runtime.register(actor.id(), Set.of("machine"), Set.of(), Duration.ofMinutes(1));
        var token = runtime.claim(id, actor, registration.generation(), Duration.ofSeconds(30)).orElseThrow().lease().token();
        runtime.start(id, "task", token, actor, registration.generation());
        runtime.complete(id, "task", token, actor, registration.generation(), Map.of(), "default");
        assertEquals(actor, workflows.get(id).auditTrail().stream().filter(event -> event.action().equals("COMPLETED")).findFirst().orElseThrow().actor());
    }

    @Test void failureIsReportedThroughTheAuthenticatedPort() {
        var id = submit("human");
        var token = runtime.claim(id, human, 0, Duration.ofMinutes(1)).orElseThrow().lease().token();
        runtime.start(id, "task", token, human, 0);
        runtime.fail(id, "task", token, human, 0, "review rejected");
        assertEquals("review rejected", workflows.get(id).tasks().get("task").error());
        assertTrue(workflows.get(id).auditTrail().stream().anyMatch(event -> event.action().equals("FAILED") && event.actor().equals(human)));
    }

    @Test void runtimeQueriesProvidePaginationSchedulesReadinessAndOnlyLiveWorkers() {
        for (int i = 0; i < 3; i++) submit("machine");
        var first = runtime.activeWorkflows(null, 1);
        var rest = runtime.activeWorkflows(first.getFirst().id(), 100);
        assertEquals(1, first.size());
        assertEquals(2, rest.size());
        assertFalse(rest.stream().anyMatch(workflow -> workflow.id().equals(first.getFirst().id())));
        assertThrows(IllegalArgumentException.class, () -> runtime.activeWorkflows(null, 0));
        assertThrows(IllegalArgumentException.class, () -> runtime.activeWorkflows(null, 1001));
        var schedule = runtime.schedule("policy", null, "UTC", clock.now.plusSeconds(60), human);
        assertEquals(schedule, runtime.getSchedule(schedule.id()));
        assertThrows(NoSuchElementException.class, () -> runtime.getSchedule(UUID.randomUUID()));
        runtime.register(worker.id(), Set.of("machine"), Set.of(), Duration.ofSeconds(10));
        assertEquals(1, runtime.workers().size());
        clock.now = clock.now.plusSeconds(10);
        assertTrue(runtime.workers().isEmpty());
        workflows.cancel(first.getFirst().id(), human);
        assertEquals(2, runtime.activeWorkflows(null, 100).size());
        assertTrue(runtime.healthy());
    }

    private UUID submit(String kind) {
        var task = new TaskDefinition("task", "echo", Set.of(), Map.of(), Duration.ofMinutes(10), RetryPolicy.none(), 0, kind);
        return workflows.submit(new WorkflowDefinition("policy", List.of(task), 1)).id();
    }
    private static final class MutableClock extends Clock {
        private Instant now = Instant.parse("2026-11-17T00:00:00Z");
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return now; }
    }
}
