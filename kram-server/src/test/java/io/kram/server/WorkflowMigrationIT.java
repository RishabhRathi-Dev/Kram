package io.kram.server;

import io.kram.engine.domain.*;
import io.kram.api.task.HumanTaskApi;
import org.junit.jupiter.api.Test;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;
import static io.kram.server.GraphWorkflowIT.*;

class WorkflowMigrationIT {
    private static final Duration LEASE = Duration.ofMinutes(5);
    private static final Actor AUTHOR = new Actor("human", "designer");

    @Test
    void publicationMigratesEveryInstanceAndFencesOutstandingLeases() {
        var engine = engine();
        var v1 = dag(1, "a", false);
        var live = engine.submit(v1);
        var done = engine.submit(v1);
        var first = engine.claim(live.id(), "worker", LEASE).orElseThrow();
        finish(engine, first, "default");
        var outstanding = engine.claim(live.id(), "worker", LEASE).orElseThrow();
        engine.start(live.id(), "b", outstanding.lease().token());
        finish(engine, engine.claim(done.id(), "worker", LEASE).orElseThrow(), "default");
        finish(engine, engine.claim(done.id(), "worker", LEASE).orElseThrow(), "default");
        var oldAudit = engine.get(live.id()).auditTrail();
        var plan = new MigrationPlan(Map.of("a", MigrationPlan.Node.keep("renamed"), "b", MigrationPlan.Node.keep("b")), null);
        var v2 = dag(2, "renamed", true);
        engine.publish(v2, plan, AUTHOR);
        var migrated = engine.get(live.id());
        assertEquals(v2, migrated.definition());
        assertEquals(2, engine.get(done.id()).definition().revision());
        assertEquals(WorkflowStatus.COMPLETED, engine.get(done.id()).status());
        assertEquals(TaskStatus.SKIPPED, engine.get(done.id()).tasks().get("c").status());
        assertEquals(TaskStatus.SUCCESS, migrated.tasks().get("renamed").status());
        assertEquals(first.executionKey(), migrated.tasks().get("renamed").executionKey());
        assertEquals(outstanding.executionKey(), migrated.tasks().get("b").executionKey());
        assertNull(migrated.tasks().get("b").lease());
        assertEquals(oldAudit, migrated.auditTrail().subList(0, oldAudit.size()));
        assertThrows(LeaseRejectedException.class, () -> engine.complete(live.id(), "b", outstanding.lease().token(), Map.of()));
        assertThrows(IllegalArgumentException.class, () -> engine.submit(v1));
        assertEquals(v2, engine.submit(v2).definition());
        assertEquals(2, engine.history(v1.name()).size());
        assertEquals(plan, engine.history(v1.name()).getLast().migration());
        assertEquals(AUTHOR, engine.history(v1.name()).getLast().actor());
        finish(engine, engine.claim(live.id(), "worker", LEASE).orElseThrow(), "default");
        finish(engine, engine.claim(live.id(), "worker", LEASE).orElseThrow(), "default");
        assertEquals(WorkflowStatus.COMPLETED, engine.get(live.id()).status());
    }

    @Test
    void mappingsAreMandatoryCompleteAndUnambiguous() {
        var engine = engine();
        engine.submit(dag(1, "a", false));
        var next = dag(2, "a", false);
        assertThrows(NullPointerException.class, () -> engine.publish(next, null, AUTHOR));
        assertThrows(IllegalArgumentException.class, () -> engine.publish(next, new MigrationPlan(Map.of("a", MigrationPlan.Node.keep("a")), null), AUTHOR));
        assertThrows(IllegalArgumentException.class, () -> engine.publish(next, new MigrationPlan(Map.of("a", MigrationPlan.Node.keep("a"), "b", MigrationPlan.Node.keep("a")), null), AUTHOR));
        assertThrows(IllegalArgumentException.class, () -> engine.submit(next));
        assertThrows(IllegalArgumentException.class, () -> engine.publish(dag(3, "a", false), identity(), AUTHOR));
        assertEquals(1, engine.history(next.name()).size());
    }

    @Test
    void failedInstancesKeepTheirFailureEvidenceAfterMigration() {
        var engine = engine();
        var workflow = engine.submit(dag(1, "a", false));
        var claim = engine.claim(workflow.id(), "worker", LEASE).orElseThrow();
        engine.fail(workflow.id(), "a", claim.lease().token(), "permanent failure");
        engine.publish(dag(2, "a", true), identity(), AUTHOR);
        var migrated = engine.get(workflow.id());
        assertEquals(WorkflowStatus.FAILED, migrated.status());
        assertEquals(TaskStatus.DEAD_LETTER, migrated.tasks().get("a").status());
        assertEquals("permanent failure", migrated.tasks().get("a").error());
        assertEquals(TaskStatus.CANCELLED, migrated.tasks().get("b").status());
        assertEquals(TaskStatus.SKIPPED, migrated.tasks().get("c").status());
    }

    @Test
    void oneInvalidInstanceRollsBackTheEntirePublication() {
        var engine = engine();
        var atReview = engine.submit(review(1));
        var atEnd = engine.submit(review(1));
        var claim = new HumanTaskApi(engine).claim(atEnd.id(), "alice", LEASE).orElseThrow();
        finish(engine, claim, "approve");
        var beforeReview = engine.get(atReview.id());
        var beforeEnd = engine.get(atEnd.id());
        var next = new WorkflowDefinition("review", List.of(task("end", "machine")), 1, 2, new WorkflowGraph("end", "end", List.of()));
        var plan = new MigrationPlan(Map.of("review", MigrationPlan.Node.remove(), "end", MigrationPlan.Node.keep("end")), null);
        assertThrows(IllegalArgumentException.class, () -> engine.publish(next, plan, AUTHOR));
        assertEquals(beforeReview, engine.get(atReview.id()));
        assertEquals(beforeEnd, engine.get(atEnd.id()));
        assertEquals(1, engine.history("review").size());
        engine.publish(next, new MigrationPlan(plan.nodes(), "end"), AUTHOR);
        assertEquals("end", engine.get(atReview.id()).cursor());
        assertEquals(2, engine.get(atEnd.id()).definition().revision());
    }

    @Test
    void resettingAnUpstreamNodeAlsoInvalidatesPreservedDownstreamSuccesses() {
        var engine = engine();
        var a = task("a", "machine");
        var b = dependent("b", "a");
        var c = dependent("c", "b");
        var v1 = new WorkflowDefinition("reset", List.of(a, b, c), 1);
        var workflow = engine.submit(v1);
        finish(engine, engine.claim(workflow.id(), "worker", LEASE).orElseThrow(), "default");
        finish(engine, engine.claim(workflow.id(), "worker", LEASE).orElseThrow(), "default");
        var oldB = engine.get(workflow.id()).tasks().get("b").executionKey();
        var plan = new MigrationPlan(Map.of("a", new MigrationPlan.Node("a", true), "b", MigrationPlan.Node.keep("b"), "c", MigrationPlan.Node.keep("c")), null);
        engine.publish(new WorkflowDefinition("reset", v1.tasks(), 1, 2, null), plan, AUTHOR);
        var migrated = engine.get(workflow.id());
        assertEquals(TaskStatus.SCHEDULED, migrated.tasks().get("a").status());
        assertEquals(TaskStatus.PENDING, migrated.tasks().get("b").status());
        assertNotEquals(oldB, migrated.tasks().get("b").executionKey());
    }

    @Test
    void concurrentClaimsAndPublicationCannotLeaveAnInstanceOnTheOldVersion() throws Exception {
        var engine = engine();
        var workflow = engine.submit(dag(1, "a", false));
        var gate = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var claim = pool.submit(() -> { gate.await(); return engine.claim(workflow.id(), "worker", LEASE); });
            var publication = pool.submit(() -> { gate.await(); return engine.publish(dag(2, "a", false), identity(), AUTHOR); });
            gate.countDown();
            var assignment = claim.get(5, TimeUnit.SECONDS);
            publication.get(5, TimeUnit.SECONDS);
            var current = engine.get(workflow.id());
            assertEquals(2, current.definition().revision());
            if (assignment.isPresent() && current.tasks().get("a").lease() != null) {
                assertEquals(assignment.get().lease().token(), current.tasks().get("a").lease().token());
            }
        }
    }

    private static MigrationPlan identity() {
        return new MigrationPlan(Map.of("a", MigrationPlan.Node.keep("a"), "b", MigrationPlan.Node.keep("b")), null);
    }

    private static WorkflowDefinition dag(int revision, String first, boolean extra) {
        var tasks = new ArrayList<>(List.of(task(first, "machine"), dependent("b", first)));
        if (extra) tasks.add(dependent("c", "b"));
        return new WorkflowDefinition("migration", tasks, 1, revision, null);
    }

    private static TaskDefinition dependent(String id, String dependency) {
        return new TaskDefinition(id, "echo", Set.of(dependency), Map.of(), Duration.ofHours(1), RetryPolicy.none(), 0);
    }
}
