package io.kram.server;

import io.kram.api.task.HumanTaskApi;
import io.kram.api.workflow.WorkflowApi;
import io.kram.engine.application.WorkflowService;
import io.kram.engine.domain.*;
import io.kram.engine.port.in.TaskAssignment;
import io.kram.persistence.memory.InMemoryWorkflowRepository;
import io.kram.worker.execution.LocalWorker;
import io.kram.worker.handler.TaskContext;
import io.kram.worker.handler.TaskHandler;
import org.junit.jupiter.api.Test;
import java.time.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class GraphWorkflowIT {
    private static final Instant NOW = Instant.parse("2026-10-25T00:00:00Z");
    private static final Duration LEASE = Duration.ofMinutes(5);
    private static final Actor AUTHOR = new Actor("human", "designer");

    @Test
    void loopVisitsHaveIndependentIdentityAndHumanActionsAreAudited() {
        var engine = engine();
        var workflow = engine.submit(review(1), AUTHOR);
        var humans = new HumanTaskApi(engine);
        assertTrue(engine.claim(workflow.id(), "machine", LEASE).isEmpty());
        var first = humans.claim(workflow.id(), "alice", LEASE).orElseThrow();
        humans.start(workflow.id(), "review", first.lease().token());
        assertThrows(IllegalArgumentException.class, () -> humans.complete(workflow.id(), "review", first.lease().token(), Map.of(), "unknown"));
        humans.complete(workflow.id(), "review", first.lease().token(), Map.of("reason", "revise"), "again");
        var second = humans.claim(workflow.id(), "bob", LEASE).orElseThrow();
        assertNotEquals(first.idempotencyKey(), second.idempotencyKey());
        assertEquals(1, second.attempt());
        // Late duplicate completion of the first visit must not advance the second visit.
        var before = engine.get(workflow.id());
        humans.complete(workflow.id(), "review", first.lease().token(), Map.of(), "approve");
        assertEquals(before, engine.get(workflow.id()));
        assertThrows(LeaseRejectedException.class, () -> engine.fail(workflow.id(), "review", first.lease().token(), "late"));
        humans.start(workflow.id(), "review", second.lease().token());
        humans.complete(workflow.id(), "review", second.lease().token(), Map.of(), "approve");
        assertTrue(new LocalWorker(engine, "machine", LEASE, Map.of("echo", context -> Map.of())).runOnce(workflow.id()));
        var completed = engine.get(workflow.id());
        assertEquals(WorkflowStatus.COMPLETED, completed.status());
        var actions = completed.auditTrail().stream().filter(e -> e.action().equals("COMPLETED")).toList();
        assertEquals(List.of("alice", "bob", "machine"), actions.stream().map(e -> e.actor().id()).toList());
        assertEquals("revise", actions.getFirst().details().get("output.reason"));
        assertEquals(first.executionKey(), actions.getFirst().details().get("executionKey"));
        assertEquals(AUTHOR, completed.auditTrail().getFirst().actor());
        var view = new WorkflowApi(engine).get(workflow.id());
        assertFalse(view.toString().contains(first.lease().token().toString()));
        assertThrows(UnsupportedOperationException.class, () -> view.auditTrail().clear());
    }

    @Test
    void machineHandlerCanSelectNamedRoutes() {
        var engine = engine();
        var graph = new WorkflowGraph("work", "end", List.of(new WorkflowGraph.Edge("work", "done", "end")));
        var workflow = engine.submit(new WorkflowDefinition("machine-route", List.of(task("work", "machine"), task("end", "machine")), 1, 1, graph));
        var handler = new TaskHandler() {
            @Override public Map<String, String> execute(TaskContext context) { return Map.of(); }
            @Override public String outcome(Map<String, String> output) { return "done"; }
        };
        var worker = new LocalWorker(engine, "worker", LEASE, Map.of("echo", handler));
        assertTrue(worker.runOnce(workflow.id()));
        assertTrue(worker.runOnce(workflow.id()));
        assertEquals(WorkflowStatus.COMPLETED, engine.get(workflow.id()).status());
    }

    @Test
    void rejectsClosedCyclesAmbiguousRoutesAndOutgoingSinkEdges() {
        var nodes = List.of(task("review", "human"), task("end", "machine"));
        assertThrows(IllegalArgumentException.class, () -> new WorkflowDefinition("closed", nodes, 1, 1,
                new WorkflowGraph("review", "end", List.of(new WorkflowGraph.Edge("review", "again", "review")))));
        assertThrows(IllegalArgumentException.class, () -> new WorkflowDefinition("ambiguous", nodes, 1, 1,
                new WorkflowGraph("review", "end", List.of(new WorkflowGraph.Edge("review", "done", "end"), new WorkflowGraph.Edge("review", "done", "review")))));
        assertThrows(IllegalArgumentException.class, () -> new WorkflowDefinition("sink", nodes, 1, 1,
                new WorkflowGraph("review", "end", List.of(new WorkflowGraph.Edge("review", "done", "end"), new WorkflowGraph.Edge("end", "back", "review")))));
    }

    @Test
    void arbitraryTaskKindsAreHandledThroughTheSamePort() {
        var engine = engine();
        var workflow = engine.submit(new WorkflowDefinition("external", List.of(task("signal", "webhook")), 1));
        assertTrue(engine.claim(workflow.id(), "machine", LEASE).isEmpty());
        var claim = engine.claim(workflow.id(), new Actor("service", "callback"), Set.of("webhook"), Set.of("echo"), LEASE).orElseThrow();
        finish(engine, claim, "default");
        assertEquals(new Actor("service", "callback"), engine.get(workflow.id()).auditTrail().stream()
                .filter(e -> e.action().equals("COMPLETED")).findFirst().orElseThrow().actor());
    }

    @Test
    void reachingSinkSkipsUnvisitedBranches() {
        var engine = engine();
        var graph = new WorkflowGraph("entry", "end", List.of(
                new WorkflowGraph.Edge("entry", "short", "end"),
                new WorkflowGraph.Edge("entry", "long", "other"),
                new WorkflowGraph.Edge("other", "default", "end")));
        var workflow = engine.submit(new WorkflowDefinition("branch", List.of(task("entry", "machine"),
                task("other", "machine"), task("end", "machine")), 1, 1, graph));
        finish(engine, engine.claim(workflow.id(), "worker", LEASE).orElseThrow(), "short");
        finish(engine, engine.claim(workflow.id(), "worker", LEASE).orElseThrow(), "default");
        assertEquals(WorkflowStatus.COMPLETED, engine.get(workflow.id()).status());
        assertEquals(TaskStatus.SKIPPED, engine.get(workflow.id()).tasks().get("other").status());
    }

    static WorkflowDefinition review(int revision) {
        return new WorkflowDefinition("review", List.of(task("review", "human"), task("end", "machine")), 1, revision,
                new WorkflowGraph("review", "end", List.of(new WorkflowGraph.Edge("review", "again", "review"),
                        new WorkflowGraph.Edge("review", "approve", "end"))));
    }

    static TaskDefinition task(String id, String kind) {
        return new TaskDefinition(id, "echo", Set.of(), Map.of(), Duration.ofHours(1), RetryPolicy.none(), 0, kind);
    }

    static WorkflowService engine() { return new WorkflowService(new InMemoryWorkflowRepository(), Clock.fixed(NOW, ZoneOffset.UTC)); }

    static void finish(WorkflowService engine, TaskAssignment claim, String outcome) {
        engine.start(claim.workflowId(), claim.task().id(), claim.lease().token());
        engine.complete(claim.workflowId(), claim.task().id(), claim.lease().token(), Map.of(), outcome);
    }
}
