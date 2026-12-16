package io.kram.server;

import io.kram.api.workflow.WorkflowApi;
import io.kram.engine.application.WorkflowService;
import io.kram.engine.domain.Actor;
import io.kram.engine.domain.RetryPolicy;
import io.kram.engine.domain.TaskDefinition;
import io.kram.engine.domain.TaskStatus;
import io.kram.engine.domain.WorkflowDefinition;
import io.kram.engine.domain.WorkflowStatus;
import io.kram.engine.port.in.TaskAssignment;
import io.kram.engine.port.in.TaskOperations;
import io.kram.persistence.memory.InMemoryWorkflowRepository;
import io.kram.worker.execution.LocalWorker;
import org.junit.jupiter.api.Test;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

class LocalRuntimeIT {
    @Test
    void clientAndWorkerExecuteDagThroughPorts() {
        var engine = new WorkflowService(new InMemoryWorkflowRepository(), Clock.systemUTC());
        var api = new WorkflowApi(engine);
        var seen = new ArrayList<String>();
        var worker = new LocalWorker(engine, "worker", Duration.ofSeconds(30), Map.of("echo", context -> {
            seen.add(context.assignment().task().id());
            context.heartbeat().run();
            return Map.of("result", "ok");
        }));
        var submitted = api.submit(new WorkflowDefinition("dag", List.of(task("a", Set.of(), RetryPolicy.none()),
                task("b", Set.of("a"), RetryPolicy.none())), 2));
        assertTrue(worker.runOnce(submitted.id()));
        assertTrue(worker.runOnce(submitted.id()));
        assertFalse(worker.runOnce(submitted.id()));
        assertEquals(List.of("a", "b"), seen);
        assertEquals("COMPLETED", api.get(submitted.id()).status());
        assertEquals(Map.of("result", "ok"), engine.get(submitted.id()).tasks().get("b").output());
    }

    @Test
    void failedManualRenewalLeavesTheAttemptForLeaseRecovery() {
        var clock = new MutableClock();
        var engine = new WorkflowService(new InMemoryWorkflowRepository(), clock);
        var api = new WorkflowApi(engine);
        var policy = new RetryPolicy(2, Duration.ZERO, 1, Duration.ZERO);
        var definition = new WorkflowDefinition("renew", List.of(task("a", Set.of(), policy)), 1);
        var id = api.submit(definition, Actor.SYSTEM, "renewal-test").id();
        var timeout = new IllegalStateException("Heartbeat response lost");
        var operations = (TaskOperations) java.lang.reflect.Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{TaskOperations.class}, (proxy, method, args) -> {
                    var result = method.invoke(engine, args);
                    if (method.getName().equals("heartbeat")) throw timeout;
                    return result;
                });
        try (var worker = new LocalWorker(operations, "worker", Duration.ofSeconds(30), Map.of("echo", context -> {
            clock.now = clock.now.plusSeconds(10);
            context.heartbeat().run();
            return Map.of();
        }))) {
            assertSame(timeout, assertThrows(IllegalStateException.class, () -> worker.runOnce(id)));
        }
        var current = api.submit(definition, Actor.SYSTEM, "renewal-test");
        assertEquals(id, current.id());
        assertEquals("RUNNING", current.taskStatuses().get("a"));
        assertFalse(current.auditTrail().stream().anyMatch(event -> event.action().equals("FAILED")));
        clock.now = clock.now.plusSeconds(21);
        assertTrue(engine.claim(id, "other", Duration.ofSeconds(30)).isEmpty(), "The accepted renewal is still in force");
        clock.now = clock.now.plusSeconds(10);
        assertEquals(2, engine.claim(id, "other", Duration.ofSeconds(30)).orElseThrow().attempt());
    }

    @Test
    void competingWorkersCannotClaimSameTask() throws Exception {
        var engine = new WorkflowService(new InMemoryWorkflowRepository(), Clock.systemUTC());
        var workflow = engine.submit(new WorkflowDefinition("race", List.of(task("a", Set.of(), RetryPolicy.none())), 1));
        var start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(8)) {
            var claims = new ArrayList<Future<Optional<TaskAssignment>>>();
            for (int i = 0; i < 8; i++) {
                String worker = "worker-" + i;
                claims.add(pool.submit(() -> {
                    start.await();
                    return engine.claim(workflow.id(), worker, Duration.ofMinutes(1));
                }));
            }
            start.countDown();
            int claimed = 0;
            for (var future : claims) if (future.get(5, TimeUnit.SECONDS).isPresent()) claimed++;
            assertEquals(1, claimed);
        }
    }

    @Test
    void retryStateSurvivesApplicationServiceRecreation() {
        var repository = new InMemoryWorkflowRepository();
        var clock = new MutableClock();
        var engine = new WorkflowService(repository, clock);
        var retry = new RetryPolicy(2, Duration.ofSeconds(2), 2, Duration.ofSeconds(10));
        var workflow = engine.submit(new WorkflowDefinition("retry", List.of(task("a", Set.of(), retry)), 1));
        var calls = new AtomicInteger();
        var worker = new LocalWorker(engine, "first", Duration.ofSeconds(30), Map.of("echo", context -> {
            calls.incrementAndGet();
            throw new IllegalStateException("try again");
        }));
        worker.runOnce(workflow.id());
        assertEquals(TaskStatus.RETRYING, engine.get(workflow.id()).tasks().get("a").status());
        var restarted = new WorkflowService(repository, clock);
        var recoveredWorker = new LocalWorker(restarted, "second", Duration.ofSeconds(30), Map.of("echo", context -> {
            calls.incrementAndGet();
            return Map.of();
        }));
        assertFalse(recoveredWorker.runOnce(workflow.id()));
        clock.now = clock.now.plusSeconds(2);
        assertTrue(recoveredWorker.runOnce(workflow.id()));
        assertEquals(2, calls.get());
        assertEquals(WorkflowStatus.COMPLETED, restarted.get(workflow.id()).status());
    }

    @Test
    void repositoryRejectsStaleWrite() {
        var repository = new InMemoryWorkflowRepository();
        var engine = new WorkflowService(repository, Clock.systemUTC());
        var original = engine.submit(new WorkflowDefinition("cas", List.of(task("a", Set.of(), RetryPolicy.none())), 1));
        var advanced = original.advance(Instant.now());
        assertTrue(repository.compareAndSet(original.version(), advanced));
        assertFalse(repository.compareAndSet(original.version(), advanced));
        assertEquals(advanced, repository.find(original.id()).orElseThrow());
    }

    @Test
    void missingHandlerBecomesVisiblePermanentFailure() {
        var engine = new WorkflowService(new InMemoryWorkflowRepository(), Clock.systemUTC());
        var workflow = engine.submit(new WorkflowDefinition("unhandled", List.of(task("a", Set.of(), RetryPolicy.none())), 1));
        assertTrue(new LocalWorker(engine, "worker", Duration.ofSeconds(30), Map.of()).runOnce(workflow.id()));
        assertEquals(WorkflowStatus.FAILED, engine.get(workflow.id()).status());
        assertTrue(engine.get(workflow.id()).tasks().get("a").error().contains("No handler"));
    }

    private static TaskDefinition task(String id, Set<String> dependencies, RetryPolicy retry) {
        return new TaskDefinition(id, "echo", dependencies, Map.of(), Duration.ofMinutes(1), retry, 0);
    }

    private static final class MutableClock extends Clock {
        private Instant now = Instant.parse("2026-10-25T00:00:00Z");
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return Clock.fixed(now, zone); }
        @Override public Instant instant() { return now; }
    }
}
