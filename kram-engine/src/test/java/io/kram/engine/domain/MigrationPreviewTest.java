package io.kram.engine.domain;

import org.junit.jupiter.api.Test;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;

class MigrationPreviewTest {
    private static final Instant NOW = Instant.parse("2026-12-01T00:00:00Z");
    private static final Actor AUTHOR = new Actor("human", "designer");

    @Test
    void suggestionPreservesOnlyUnchangedTasksAndDoesNotGuessRenames() {
        var old = new WorkflowDefinition("process", List.of(task("a"), task("b"), task("c")), 1);
        var changed = new TaskDefinition("b", "b", Set.of(), Map.of("new", "input"), Duration.ofMinutes(1), RetryPolicy.none(), 0);
        var next = new WorkflowDefinition("process", List.of(task("a"), changed, task("d")), 1, 2, null);
        var plan = MigrationPlan.suggest(old, next);
        assertEquals(MigrationPlan.Node.keep("a"), plan.nodes().get("a"));
        assertEquals(MigrationPlan.Node.reset("b"), plan.nodes().get("b"));
        assertEquals(MigrationPlan.Node.remove(), plan.nodes().get("c"));
        assertNull(plan.resumeAt());
        assertDoesNotThrow(() -> plan.validate(old, next));
    }

    @Test
    void previewsLiveLeaseRevocationAndTransitiveResetWithoutChangingState() {
        var old = new WorkflowDefinition("process", List.of(task("a"), dependent("b", "a"), dependent("c", "b")), 1);
        var workflow = run(run(Workflow.create(UUID.randomUUID(), old, NOW), "a"), "b");
        workflow = workflow.claim("worker", Set.of("machine"), Set.of("c"), Duration.ofMinutes(1), UUID.randomUUID(), NOW);
        var unchanged = workflow;
        var next = new WorkflowDefinition("process", old.tasks(), 1, 2, null);
        var plan = new MigrationPlan(Map.of("a", MigrationPlan.Node.reset("a"), "b", MigrationPlan.Node.keep("b"),
                "c", MigrationPlan.Node.keep("c")), null);
        var preview = MigrationPreview.evaluate(old, next, plan, AUTHOR, NOW, List.of(workflow));
        assertTrue(preview.migratable());
        assertEquals(1, preview.instanceCount());
        var changes = preview.instances().getFirst().tasks();
        assertEquals(MigrationPreview.Action.RESET, changes.get(0).action());
        assertEquals(MigrationPreview.Action.RESET, changes.get(1).action());
        assertEquals(MigrationPreview.Action.REQUEUE, changes.get(2).action());
        assertTrue(changes.get(2).leaseRevoked());
        assertEquals(TaskStatus.PENDING, changes.get(2).after());
        assertSame(unchanged, workflow);
        assertNotNull(workflow.tasks().get("c").lease());
        assertEquals(1, workflow.definition().revision());
        assertEquals(1, workflow.auditTrail().size());
    }

    @Test
    void previewKeepsSuggestedMappingWhenRouteConversionRequiresResume() {
        var old = new WorkflowDefinition("process", List.of(task("a")), 1);
        var next = new WorkflowDefinition("process", old.tasks(), 1, 2, new WorkflowGraph("a", "a", List.of()));
        var plan = MigrationPlan.suggest(old, next);
        var preview = MigrationPreview.evaluate(old, next, plan, AUTHOR, NOW, List.of(Workflow.create(UUID.randomUUID(), old, NOW)));
        assertFalse(preview.migratable());
        assertEquals(plan, preview.migration());
        assertTrue(preview.blockers().getFirst().contains("resume"));
        assertEquals(1, preview.instanceCount());
        assertTrue(preview.instances().isEmpty());
    }

    @Test
    void previewReportsInstanceSpecificBlockersAndTerminalImpact() {
        var old = fork(1, "a", false);
        var live = run(run(Workflow.create(UUID.randomUUID(), old, NOW), "fork"), "a");
        var terminal = live.cancel(NOW);
        var next = fork(2, "a", false);
        var nodes = identity(old);
        nodes.put("a", MigrationPlan.Node.reset("a"));
        var preview = MigrationPreview.evaluate(old, next, new MigrationPlan(nodes, null), AUTHOR, NOW, List.of(live));
        assertFalse(preview.migratable());
        assertTrue(preview.blockers().isEmpty());
        assertTrue(preview.instances().getFirst().blockers().getFirst().contains("resumeAt"));
        var terminalPreview = MigrationPreview.evaluate(old, next, new MigrationPlan(nodes, null), AUTHOR, NOW, List.of(terminal));
        assertTrue(terminalPreview.migratable());
        assertEquals(WorkflowStatus.CANCELLED, terminalPreview.instances().getFirst().resultingStatus());
        assertEquals(TaskStatus.SKIPPED, terminalPreview.instances().getFirst().tasks().stream()
                .filter(change -> "a".equals(change.source())).findFirst().orElseThrow().after());
    }

    @Test
    void renamedWaitingBranchesCanMigrateAgainAndStillJoin() {
        var old = fork(1, "a", false);
        var live = run(run(Workflow.create(UUID.randomUUID(), old, NOW), "fork"), "a");
        var next = fork(2, "renamed", false);
        var mapping = identity(old);
        mapping.put("a", MigrationPlan.Node.keep("renamed"));
        live = live.migrate(next, new MigrationPlan(mapping, null), AUTHOR, NOW);
        assertEquals(Set.of("renamed"), live.graphRuntime().waiting().values().iterator().next().arrived());
        var third = fork(3, "renamed", false);
        live = live.migrate(third, new MigrationPlan(identity(next), null), AUTHOR, NOW);
        live = run(run(run(live, "b"), "join"), "end");
        assertEquals(WorkflowStatus.COMPLETED, live.status());
    }

    @Test
    void changingOutstandingForkBranchesRequiresExplicitResume() {
        var old = fork(1, "a", false);
        var live = run(Workflow.create(UUID.randomUUID(), old, NOW), "fork");
        var next = fork(2, "a", true);
        var nodes = identity(old);
        assertThrows(IllegalArgumentException.class, () -> live.migrate(next, new MigrationPlan(nodes, null), AUTHOR, NOW));
        var resumed = live.migrate(next, new MigrationPlan(nodes, "fork"), AUTHOR, NOW);
        assertEquals(Set.of("fork"), resumed.graphRuntime().active().keySet());
        assertEquals(3, run(resumed, "fork").graphRuntime().active().size());
    }

    @Test
    void mappedActiveNodeCannotEscapeItsOutstandingJoin() {
        var old = new WorkflowDefinition("process", List.of(task("fork"), task("a"), task("x"), task("b"), task("join"), task("end")), 2, 1,
                new WorkflowGraph("fork", "end", List.of(edge("fork", "a"), edge("fork", "b"), edge("a", "x"),
                        edge("x", "join"), edge("b", "join"), edge("join", "end")), Map.of("fork", "join")));
        var live = run(run(Workflow.create(UUID.randomUUID(), old, NOW), "fork"), "a");
        var next = new WorkflowDefinition("process", List.of(task("entry"), task("fork"), task("a"), task("b"), task("join"), task("end")), 2, 2,
                new WorkflowGraph("entry", "end", List.of(new WorkflowGraph.Edge("entry", "run", "fork"),
                        new WorkflowGraph.Edge("entry", "skip", "end"), edge("fork", "a"), edge("fork", "b"),
                        edge("a", "join"), edge("b", "join"), edge("join", "end")), Map.of("fork", "join")));
        var mapping = identity(old);
        mapping.put("x", MigrationPlan.Node.keep("entry"));
        var error = assertThrows(IllegalArgumentException.class, () -> live.migrate(next, new MigrationPlan(mapping, null), AUTHOR, NOW));
        assertTrue(error.getMessage().contains("escapes its join"));
    }

    @Test
    void migratedInnerJoinMustStillReachItsHistoricalOuterJoin() {
        var tasks = List.of(task("F"), task("p"), task("q"), task("I"), task("a"), task("b"), task("K"), task("J"), task("end"));
        var edges = List.of(edge("F", "p"), edge("F", "q"), edge("p", "I"), edge("I", "a"), edge("I", "b"),
                edge("a", "K"), edge("b", "K"), edge("K", "J"), edge("q", "J"), edge("J", "end"));
        var old = new WorkflowDefinition("process", tasks, 3, 1,
                new WorkflowGraph("F", "end", edges, Map.of("F", "J", "I", "K")));
        var live = run(run(run(Workflow.create(UUID.randomUUID(), old, NOW), "F"), "p"), "I");
        var newTasks = new ArrayList<>(tasks);
        newTasks.add(task("E"));
        var next = new WorkflowDefinition("process", newTasks, 3, 2, new WorkflowGraph("E", "end", List.of(
                new WorkflowGraph.Edge("E", "outer", "F"), new WorkflowGraph.Edge("E", "inner", "I"),
                edge("F", "p"), edge("F", "q"), edge("p", "J"), edge("I", "a"), edge("I", "b"),
                edge("a", "K"), edge("b", "K"), edge("K", "end"), edge("q", "J"), edge("J", "end")), Map.of("F", "J", "I", "K")));
        var error = assertThrows(IllegalArgumentException.class,
                () -> live.migrate(next, new MigrationPlan(identity(old), null), AUTHOR, NOW));
        assertTrue(error.getMessage().contains("escapes its join"));
    }

    private static Workflow run(Workflow workflow, String task) {
        var token = UUID.randomUUID();
        return workflow.claim("worker", Set.of("machine"), Set.of(task), Duration.ofMinutes(1), token, NOW)
                .start(task, token, NOW).succeed(task, token, Map.of("result", "private"), NOW);
    }

    private static java.util.HashMap<String, MigrationPlan.Node> identity(WorkflowDefinition definition) {
        var nodes = new java.util.HashMap<String, MigrationPlan.Node>();
        definition.tasks().forEach(task -> nodes.put(task.id(), MigrationPlan.Node.keep(task.id())));
        return nodes;
    }

    private static WorkflowDefinition fork(int revision, String a, boolean extraBranch) {
        var tasks = new ArrayList<>(List.of(task("fork"), task(a), task("b"), task("join"), task("end")));
        var edges = new ArrayList<>(List.of(edge("fork", a), edge("fork", "b"), edge(a, "join"), edge("b", "join"), edge("join", "end")));
        if (extraBranch) { tasks.add(task("c")); edges.add(edge("fork", "c")); edges.add(edge("c", "join")); }
        return new WorkflowDefinition("process", tasks, 3, revision, new WorkflowGraph("fork", "end", edges, Map.of("fork", "join")));
    }
    private static WorkflowGraph.Edge edge(String from, String to) { return new WorkflowGraph.Edge(from, "default", to); }
    private static TaskDefinition task(String id) { return dependent(id); }
    private static TaskDefinition dependent(String id, String... dependencies) {
        return new TaskDefinition(id, id, Set.of(dependencies), Map.of(), Duration.ofMinutes(1), RetryPolicy.none(), 0);
    }
}
