package io.kram.server;

import io.kram.engine.application.*;
import io.kram.engine.domain.*;
import io.kram.engine.port.out.WorkflowObserver;
import io.kram.persistence.memory.InMemoryWorkflowRepository;
import io.kram.worker.execution.LocalWorker;
import org.junit.jupiter.api.Test;
import java.time.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class AdvancedExecutionIT {
    @Test void parallelForksJoinWithinEachLoopVisit() {
        var engine = GraphWorkflowIT.engine();
        var edges = List.of(new WorkflowGraph.Edge("fork", "default", "a"), new WorkflowGraph.Edge("fork", "default", "b"),
                new WorkflowGraph.Edge("a", "default", "join"), new WorkflowGraph.Edge("b", "default", "join"),
                new WorkflowGraph.Edge("join", "again", "fork"), new WorkflowGraph.Edge("join", "done", "end"));
        var definition = new WorkflowDefinition("parallel-loop", List.of(task("fork"), task("a"), task("b"), task("join"), task("end")), 2,
                1, new WorkflowGraph("fork", "end", edges, Map.of("fork", "join")));
        var workflow = engine.submit(definition);
        for (int visit = 0; visit < 2; visit++) {
            GraphWorkflowIT.finish(engine, engine.claim(workflow.id(), "worker", Duration.ofMinutes(1)).orElseThrow(), "default");
            var a = engine.claim(workflow.id(), "worker-a", Duration.ofMinutes(1)).orElseThrow();
            var b = engine.claim(workflow.id(), "worker-b", Duration.ofMinutes(1)).orElseThrow();
            assertEquals(Set.of("a", "b"), Set.of(a.task().id(), b.task().id()));
            GraphWorkflowIT.finish(engine, a, "default");
            assertTrue(engine.claim(workflow.id(), "too-early", Duration.ofMinutes(1)).isEmpty());
            GraphWorkflowIT.finish(engine, b, "default");
            var join = engine.claim(workflow.id(), "joiner", Duration.ofMinutes(1)).orElseThrow();
            assertEquals("join", join.task().id());
            GraphWorkflowIT.finish(engine, join, visit == 0 ? "again" : "done");
        }
        GraphWorkflowIT.finish(engine, engine.claim(workflow.id(), "worker", Duration.ofMinutes(1)).orElseThrow(), "default");
        assertEquals(WorkflowStatus.COMPLETED, engine.get(workflow.id()).status());
    }

    @Test void sagaCompensatesInReverseCompletionOrder() {
        var engine = GraphWorkflowIT.engine();
        var tasks = List.of(new TaskDefinition("a", "effect", Set.of(), Map.of(), Duration.ofMinutes(1), RetryPolicy.none(), 0, "machine", "undo"),
                new TaskDefinition("b", "effect", Set.of("a"), Map.of(), Duration.ofMinutes(1), RetryPolicy.none(), 0, "machine", "undo"),
                new TaskDefinition("c", "fail", Set.of("b"), Map.of(), Duration.ofMinutes(1), RetryPolicy.none(), 0));
        var workflow = engine.submit(new WorkflowDefinition("saga", tasks, 1));
        var undone = new ArrayList<String>();
        var worker = new LocalWorker(engine, "worker", Duration.ofMinutes(1), Map.of("effect", c -> Map.of("receipt", c.assignment().task().id()),
                "fail", c -> { throw new IllegalStateException("shipment failed"); },
                "undo", c -> { undone.add(c.assignment().task().input().get("originalTaskId")); return Map.of(); }));
        for (int i = 0; i < 5; i++) assertTrue(worker.runOnce(workflow.id()));
        assertEquals(List.of("b", "a"), undone);
        assertEquals(WorkflowStatus.COMPENSATED, engine.get(workflow.id()).status());
        var replay = engine.replay(workflow.id(), new Actor("human", "operator"));
        assertNotEquals(workflow.id(), replay.id());
        assertTrue(replay.auditTrail().stream().anyMatch(e -> e.action().equals("REPLAYED")));
    }

    @Test void limitsApplyAcrossWorkflowInstances() {
        var repository = new InMemoryWorkflowRepository();
        var engine = new WorkflowService(repository, Clock.systemUTC(), new ExecutionLimits(1, Map.of("echo", 1)), WorkflowObserver.NONE);
        var definition = new WorkflowDefinition("limited", List.of(task("a")), 1);
        var first = engine.submit(definition); var second = engine.submit(definition);
        var claim = engine.claim(first.id(), "one", Duration.ofMinutes(1)).orElseThrow();
        assertTrue(engine.claim(second.id(), "two", Duration.ofMinutes(1)).isEmpty());
        GraphWorkflowIT.finish(engine, claim, "default");
        assertTrue(engine.claim(second.id(), "two", Duration.ofMinutes(1)).isPresent());
    }

    @Test void scheduledFiringIsIdempotentAndWorkerGenerationsAreFenced() {
        var repository = new InMemoryWorkflowRepository(); var engine = new WorkflowService(repository, Clock.systemUTC());
        engine.submit(new WorkflowDefinition("scheduled", List.of(task("a")), 1));
        var runtime = new RuntimeService(repository, engine, (cron, zone, after) -> after.plusSeconds(60), Clock.systemUTC());
        var schedule = runtime.schedule("scheduled", null, "UTC", Instant.EPOCH, Actor.SYSTEM);
        runtime.tickBatch(); runtime.tickBatch();
        assertFalse(repository.schedule(schedule.id()).orElseThrow().enabled());
        assertEquals(2, repository.scanActive(null, 100).size());
        var first = runtime.register("worker", Set.of("machine"), Set.of("echo"), Duration.ofMinutes(1));
        var second = runtime.register("worker", Set.of("machine"), Set.of("echo"), Duration.ofMinutes(1));
        assertThrows(LeaseRejectedException.class, () -> runtime.heartbeatWorker("worker", first.generation(), Duration.ofMinutes(1)));
        assertEquals(second.generation(), runtime.heartbeatWorker("worker", second.generation(), Duration.ofMinutes(1)).generation());
    }

    private static TaskDefinition task(String id) { return GraphWorkflowIT.task(id, "machine"); }
}
