package io.kram.engine.domain;

import org.junit.jupiter.api.Test;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;

class WorkflowTest {
    private static final Instant NOW = Instant.parse("2026-10-25T00:00:00Z");
    private static final Duration LEASE = Duration.ofSeconds(10);
    private static final RetryPolicy RETRY = new RetryPolicy(3, Duration.ofSeconds(2), 2, Duration.ofSeconds(5));

    @Test
    void rejectsCyclesUnknownDependenciesAndDuplicates() {
        var a = task("a", Set.of("b"), RETRY, 0);
        var b = task("b", Set.of("a"), RETRY, 0);
        assertThrows(IllegalArgumentException.class, () -> new WorkflowDefinition("cycle", List.of(a, b), 1));
        assertThrows(IllegalArgumentException.class, () -> new WorkflowDefinition("missing", List.of(a), 1));
        assertThrows(IllegalArgumentException.class, () -> new WorkflowDefinition("duplicate", List.of(b, b), 1));
        assertThrows(IllegalArgumentException.class, () -> new WorkflowDefinition("empty", List.of(), 1));
    }

    @Test
    void executesDiamondOnlyAfterAllDependenciesSucceed() {
        var workflow = workflow(2, task("a", Set.of(), RETRY, 0), task("b", Set.of("a"), RETRY, 0),
                task("c", Set.of("a"), RETRY, 0), task("d", Set.of("b", "c"), RETRY, 0));
        assertEquals(WorkflowStatus.CREATED, workflow.status());
        workflow = run(workflow, "a", NOW);
        assertEquals(TaskStatus.SCHEDULED, workflow.tasks().get("b").status());
        assertEquals(TaskStatus.PENDING, workflow.tasks().get("d").status());
        workflow = run(workflow, "b", NOW);
        assertEquals(TaskStatus.PENDING, workflow.tasks().get("d").status());
        workflow = run(workflow, "c", NOW);
        workflow = run(workflow, "d", NOW);
        assertEquals(WorkflowStatus.COMPLETED, workflow.status());
    }

    @Test
    void respectsPriorityAndConcurrencyLimit() {
        var token = UUID.randomUUID();
        var workflow = workflow(1, task("low", Set.of(), RETRY, 1), task("high", Set.of(), RETRY, 9))
                .claim("worker", LEASE, token, NOW);
        assertEquals(token, workflow.tasks().get("high").lease().token());
        var blocked = workflow.claim("other", LEASE, UUID.randomUUID(), NOW);
        assertEquals(TaskStatus.SCHEDULED, blocked.tasks().get("low").status());
        assertEquals(1, blocked.tasks().values().stream().filter(TaskExecution::active).count());
    }

    @Test
    void retriesWithBackoffAndDeadLettersAtAttemptLimit() {
        var workflow = workflow(1, task("a", Set.of(), RETRY, 0));
        var now = NOW;
        for (int attempt = 1; attempt <= 3; attempt++) {
            var token = UUID.randomUUID();
            workflow = workflow.claim("worker", LEASE, token, now).start("a", token, now).fail("a", token, "failure", now);
            var execution = workflow.tasks().get("a");
            assertEquals(attempt, execution.attempt());
            if (attempt < 3) {
                now = now.plus(RETRY.delayAfter(attempt));
                assertEquals(TaskStatus.RETRYING, workflow.advance(now.minusNanos(1)).tasks().get("a").status());
            }
        }
        assertEquals(WorkflowStatus.FAILED, workflow.status());
        assertEquals(TaskStatus.DEAD_LETTER, workflow.tasks().get("a").status());
        assertEquals(Duration.ofSeconds(5), RETRY.delayAfter(10));
    }

    @Test
    void recoversExpiredLeaseAndRejectsOldResults() {
        var oldToken = UUID.randomUUID();
        var workflow = workflow(1, task("a", Set.of(), RETRY, 0)).claim("old", LEASE, oldToken, NOW).start("a", oldToken, NOW);
        var expired = workflow;
        assertThrows(LeaseRejectedException.class, () -> expired.succeed("a", oldToken, Map.of(), NOW.plus(LEASE)));
        workflow = workflow.advance(NOW.plus(LEASE));
        assertEquals(TaskStatus.RETRYING, workflow.tasks().get("a").status());
        var newToken = UUID.randomUUID();
        workflow = workflow.claim("new", LEASE, newToken, NOW.plusSeconds(12));
        assertEquals(2, workflow.tasks().get("a").attempt());
        var reassigned = workflow;
        assertThrows(LeaseRejectedException.class, () -> reassigned.succeed("a", oldToken, Map.of(), NOW.plusSeconds(12)));
    }

    @Test
    void heartbeatExtendsLeaseButDoesNotExtendExecutionTimeout() {
        var definition = new TaskDefinition("a", "echo", Set.of(), Map.of(), Duration.ofSeconds(15), RETRY, 0);
        var token = UUID.randomUUID();
        var workflow = workflow(1, definition).claim("worker", LEASE, token, NOW).start("a", token, NOW)
                .heartbeat("a", token, LEASE, NOW.plusSeconds(8));
        assertEquals(TaskStatus.RUNNING, workflow.advance(NOW.plusSeconds(11)).tasks().get("a").status());
        var timedOut = workflow.advance(NOW.plusSeconds(15));
        assertEquals(TaskStatus.RETRYING, timedOut.tasks().get("a").status());
    }

    @Test
    void duplicateCompletionIsIdempotentAndSnapshotsAreImmutable() {
        var token = UUID.randomUUID();
        var original = workflow(1, task("a", Set.of(), RETRY, 0));
        var completed = original.claim("worker", LEASE, token, NOW).start("a", token, NOW)
                .succeed("a", token, Map.of("result", "ok"), NOW);
        assertSame(completed, completed.succeed("a", token, Map.of("result", "different"), NOW.plusSeconds(100)));
        assertEquals(TaskStatus.PENDING, original.tasks().get("a").status());
        assertThrows(UnsupportedOperationException.class, () -> completed.tasks().clear());
    }

    @Test
    void permanentFailureCancelsRemainingTasks() {
        var token = UUID.randomUUID();
        var workflow = workflow(1, task("a", Set.of(), RetryPolicy.none(), 0), task("b", Set.of("a"), RETRY, 0))
                .claim("worker", LEASE, token, NOW).start("a", token, NOW).fail("a", token, "permanent", NOW);
        assertEquals(TaskStatus.CANCELLED, workflow.tasks().get("b").status());
        assertSame(workflow, workflow.advance(NOW.plusSeconds(100)));
    }

    private static Workflow run(Workflow workflow, String id, Instant now) {
        var token = UUID.randomUUID();
        var claimed = workflow.claim("worker", LEASE, token, now);
        assertEquals(token, claimed.tasks().get(id).lease().token());
        return claimed.start(id, token, now).succeed(id, token, Map.of(), now);
    }

    private static Workflow workflow(int limit, TaskDefinition... tasks) {
        return Workflow.create(UUID.randomUUID(), new WorkflowDefinition("test", List.of(tasks), limit), NOW);
    }

    private static TaskDefinition task(String id, Set<String> dependencies, RetryPolicy policy, int priority) {
        return new TaskDefinition(id, "echo", dependencies, Map.of(), Duration.ofMinutes(1), policy, priority);
    }
}
