package io.kram.engine.domain;

import org.junit.jupiter.api.Test;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;

class MigrationRouteTest {
    private static final Instant NOW = Instant.parse("2026-12-01T00:00:00Z");
    private static final Actor AUTHOR = new Actor("human", "designer");

    @Test
    void historicalRouteDoesNotCompleteAtAnIntermediateRevision() {
        var v1 = definition(1, task("a"), task("b", "a"));
        var workflow = run(Workflow.create(UUID.randomUUID(), v1, NOW), "a");
        var v2 = definition(2, task("a"));
        var v3 = definition(3, task("a"), task("c", "a"));
        var p2 = new MigrationPlan(Map.of("a", MigrationPlan.Node.keep("a"), "b", MigrationPlan.Node.remove()), null);
        var p3 = new MigrationPlan(Map.of("a", MigrationPlan.Node.keep("a")), null);
        var history = List.of(revision(v2, p2), revision(v3, p3));

        var migrated = MigrationRoute.migrate(workflow, v3, history, null, AUTHOR, NOW);
        assertEquals(WorkflowStatus.RUNNING, migrated.status());
        assertEquals(TaskStatus.SUCCESS, migrated.tasks().get("a").status());
        assertEquals(TaskStatus.SCHEDULED, migrated.tasks().get("c").status());
        assertEquals(WorkflowStatus.COMPLETED, run(migrated, "c").status());
        assertEquals(List.of("2", "3"), migrated.auditTrail().stream().filter(event -> event.action().equals("MIGRATED"))
                .map(event -> event.details().get("toVersion")).toList());
        var preview = MigrationPreview.evaluateInstance(workflow, v3, history, null, AUTHOR, NOW);
        assertTrue(preview.migratable());
        assertNull(preview.migration());
        assertEquals(List.of(2, 3), preview.instances().getFirst().appliedRevisions());
        assertEquals(1, preview.instances().getFirst().fromRevision());
        assertEquals(3, preview.instances().getFirst().toRevision());
    }

    @Test
    void historicalRouteRetainsIntermediateDependencyInvalidations() {
        var v1 = definition(1, task("a"), task("b", "a"), task("hold", "b"));
        var workflow = run(run(Workflow.create(UUID.randomUUID(), v1, NOW), "a"), "b");
        var v2 = definition(2, task("a"), task("b", "a"), task("hold", "b"));
        var v3 = definition(3, task("a"), task("b"), task("hold", "b"));
        var p2 = new MigrationPlan(Map.of("a", MigrationPlan.Node.reset("a"), "b", MigrationPlan.Node.keep("b"),
                "hold", MigrationPlan.Node.keep("hold")), null);
        var p3 = new MigrationPlan(Map.of("a", MigrationPlan.Node.keep("a"), "b", MigrationPlan.Node.keep("b"),
                "hold", MigrationPlan.Node.keep("hold")), null);
        var history = List.of(revision(v2, p2), revision(v3, p3));
        var migrated = MigrationRoute.migrate(workflow, v3, history, null, AUTHOR, NOW);
        assertEquals(TaskStatus.SCHEDULED, migrated.tasks().get("b").status());
        assertNotEquals(workflow.tasks().get("b").executionKey(), migrated.tasks().get("b").executionKey());
        var preview = MigrationPreview.evaluateInstance(workflow, v3, history, null, AUTHOR, NOW);
        assertEquals(MigrationPreview.Action.RESET, preview.instances().getFirst().tasks().stream()
                .filter(change -> "b".equals(change.source())).findFirst().orElseThrow().action());
    }

    @Test
    void removedThenReintroducedNodeDoesNotReuseHistoricalOutputOrIdentity() {
        var v1 = definition(1, task("a"), task("hold", "a"));
        var workflow = run(Workflow.create(UUID.randomUUID(), v1, NOW), "a");
        var v2 = definition(2, task("hold"));
        var v3 = definition(3, task("a"), task("hold", "a"));
        var p2 = new MigrationPlan(Map.of("a", MigrationPlan.Node.remove(), "hold", MigrationPlan.Node.keep("hold")), null);
        var p3 = new MigrationPlan(Map.of("hold", MigrationPlan.Node.keep("hold")), null);
        var history = List.of(revision(v2, p2), revision(v3, p3));
        var migrated = MigrationRoute.migrate(workflow, v3, history, null, AUTHOR, NOW);
        assertEquals(TaskStatus.SCHEDULED, migrated.tasks().get("a").status());
        assertTrue(migrated.tasks().get("a").output().isEmpty());
        assertNotEquals(workflow.tasks().get("a").executionKey(), migrated.tasks().get("a").executionKey());
        var changes = MigrationPreview.evaluateInstance(workflow, v3, history, null, AUTHOR, NOW).instances().getFirst().tasks();
        assertTrue(changes.stream().anyMatch(change -> "a".equals(change.source()) && change.action() == MigrationPreview.Action.REMOVE));
        assertTrue(changes.stream().anyMatch(change -> "a".equals(change.target()) && change.action() == MigrationPreview.Action.ADD));
    }

    @Test
    void directForwardOverrideDoesNotRequireIntermediateHistoryAndIsAuditable() {
        var v1 = definition(1, task("a"));
        var workflow = Workflow.create(UUID.randomUUID(), v1, NOW);
        var v4 = definition(4, task("renamed"));
        var plan = new MigrationPlan(Map.of("a", MigrationPlan.Node.reset("renamed")), null);
        assertThrows(IllegalArgumentException.class, () -> MigrationRoute.migrate(workflow, v4, List.of(), null, AUTHOR, NOW));
        var migrated = MigrationRoute.migrate(workflow, v4, List.of(), plan, AUTHOR, NOW);
        assertEquals(4, migrated.definition().revision());
        var audit = migrated.auditTrail().stream().filter(event -> event.action().equals("MIGRATED")).findFirst().orElseThrow();
        assertEquals("renamed", audit.details().get("mapping.target.a"));
        assertEquals("true", audit.details().get("mapping.reset.a"));
        assertEquals("1", audit.details().get("fromVersion"));
        assertEquals("4", audit.details().get("toVersion"));
        assertEquals(AUTHOR, audit.actor());
        var preview = MigrationPreview.evaluateInstance(workflow, v4, List.of(), plan, AUTHOR, NOW);
        assertEquals(plan, preview.migration());
        assertEquals(List.of(4), preview.instances().getFirst().appliedRevisions());
    }

    @Test
    void sameRevisionRetryIsAnExactNoOpThatDoesNotRevokeActiveLeases() {
        var definition = definition(2, task("a"));
        var workflow = Workflow.create(UUID.randomUUID(), definition, NOW)
                .claim("worker", Duration.ofMinutes(1), UUID.randomUUID(), NOW);
        assertSame(workflow, MigrationRoute.migrate(workflow, definition, List.of(), null, AUTHOR, NOW));
        var preview = MigrationPreview.evaluateInstance(workflow, definition, List.of(), null, AUTHOR, NOW);
        assertTrue(preview.migratable());
        assertTrue(preview.instances().getFirst().appliedRevisions().isEmpty());
        assertFalse(preview.instances().getFirst().tasks().getFirst().leaseRevoked());
        assertEquals(MigrationPreview.Action.PRESERVE, preview.instances().getFirst().tasks().getFirst().action());
        assertThrows(IllegalArgumentException.class, () -> MigrationRoute.migrate(workflow, definition, List.of(),
                MigrationPlan.suggest(definition, definition), AUTHOR, NOW));
        assertThrows(IllegalArgumentException.class, () -> MigrationRoute.migrate(workflow, definition(1, task("a")), List.of(), null, AUTHOR, NOW));
    }

    @Test
    void publicationPreviewRoutesEveryPinnedRevisionAndKeepsTerminalInstancesTerminal() {
        var v1 = definition(1, task("a"));
        var v2 = definition(2, task("a"), task("b", "a"));
        var v3 = definition(3, task("a"), task("b", "a"), task("c", "b"));
        var old = run(Workflow.create(UUID.randomUUID(), v1, NOW), "a");
        var recent = Workflow.create(UUID.randomUUID(), v2, NOW);
        var p2 = MigrationPlan.suggest(v1, v2);
        var p3 = MigrationPlan.suggest(v2, v3);
        var preview = MigrationPreview.evaluatePublication(v2, v3, p3, AUTHOR, NOW, List.of(old, recent), List.of(revision(v2, p2)));
        assertTrue(preview.migratable());
        var oldImpact = preview.instances().stream().filter(instance -> instance.workflowId().equals(old.id())).findFirst().orElseThrow();
        assertEquals(List.of(2, 3), oldImpact.appliedRevisions());
        assertEquals(WorkflowStatus.COMPLETED, oldImpact.resultingStatus());
        assertEquals(TaskStatus.SKIPPED, oldImpact.tasks().stream().filter(change -> "c".equals(change.target())).findFirst().orElseThrow().after());
        assertFalse(MigrationPreview.evaluatePublication(v1, v3, MigrationPlan.suggest(v1, v3), AUTHOR, NOW, List.of(), List.of()).migratable());
    }

    @Test
    void blockedHistoricalStepIdentifiesItsRevisionsAndDirectResumeIsAuditable() {
        var v1 = new WorkflowDefinition("process", List.of(task("review"), task("end")), 1, 1,
                new WorkflowGraph("review", "end", List.of(new WorkflowGraph.Edge("review", "default", "end"))));
        var v2 = new WorkflowDefinition("process", List.of(task("end")), 1, 2, new WorkflowGraph("end", "end", List.of()));
        var v3 = new WorkflowDefinition("process", v2.tasks(), 1, 3, v2.graph());
        var p2 = new MigrationPlan(Map.of("review", MigrationPlan.Node.remove(), "end", MigrationPlan.Node.keep("end")), null);
        var p3 = new MigrationPlan(Map.of("end", MigrationPlan.Node.keep("end")), null);
        var workflow = Workflow.create(UUID.randomUUID(), v1, NOW);
        var history = List.of(revision(v2, p2), revision(v3, p3));
        var preview = MigrationPreview.evaluateInstance(workflow, v3, history, null, AUTHOR, NOW);
        assertFalse(preview.migratable());
        var blocker = preview.instances().getFirst().blockers().getFirst();
        assertTrue(blocker.contains("from revision 1 to revision 2"));
        assertTrue(blocker.contains("resumeAt"));
        assertTrue(preview.instances().getFirst().appliedRevisions().isEmpty());
        assertEquals(1, workflow.auditTrail().size());

        var override = new MigrationPlan(p2.nodes(), "end");
        var migrated = MigrationRoute.migrate(workflow, v3, history, override, AUTHOR, NOW);
        var audit = migrated.auditTrail().stream().filter(event -> event.action().equals("MIGRATED")).findFirst().orElseThrow();
        assertEquals("", audit.details().get("mapping.target.review"));
        assertEquals("false", audit.details().get("mapping.reset.review"));
        assertEquals("end", audit.details().get("mapping.target.end"));
        assertEquals("end", audit.details().get("resumeAt"));
        assertEquals("3", audit.details().get("toVersion"));
        assertEquals(WorkflowStatus.COMPLETED, run(migrated, "end").status());
    }

    private static Workflow run(Workflow workflow, String task) {
        var token = UUID.randomUUID();
        return workflow.claim("worker", Set.of("machine"), Set.of(task), Duration.ofMinutes(1), token, NOW)
                .start(task, token, NOW).succeed(task, token, Map.of("result", "private"), NOW);
    }
    private static DefinitionRevision revision(WorkflowDefinition definition, MigrationPlan plan) {
        return new DefinitionRevision(definition, plan, AUTHOR, NOW);
    }
    private static WorkflowDefinition definition(int revision, TaskDefinition... tasks) {
        return new WorkflowDefinition("process", List.of(tasks), 2, revision, null);
    }
    private static TaskDefinition task(String id, String... dependencies) {
        return new TaskDefinition(id, id, Set.of(dependencies), Map.of(), Duration.ofMinutes(1), RetryPolicy.none(), 0);
    }
}
