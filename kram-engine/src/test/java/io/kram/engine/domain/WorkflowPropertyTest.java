package io.kram.engine.domain;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;

class WorkflowPropertyTest {
    @ParameterizedTest(name = "generated DAG seed {0}")
    @ValueSource(longs = {1, 7, 23, 42, 99, 101, 256, 1024})
    void generatedDagsNeverRunBeforeDependenciesAndAlwaysComplete(long seed) {
        var random = new Random(seed);
        var definitions = new ArrayList<TaskDefinition>();
        for (int i = 0; i < 24; i++) {
            var dependencies = new HashSet<String>();
            for (int previous = 0; previous < i; previous++) {
                if (random.nextInt(5) == 0) dependencies.add("task-" + previous);
            }
            definitions.add(new TaskDefinition("task-" + i, "test", dependencies, Map.of(),
                    Duration.ofMinutes(1), RetryPolicy.none(), random.nextInt(10)));
        }
        var now = Instant.parse("2026-10-25T00:00:00Z");
        var workflow = Workflow.create(UUID.randomUUID(), new WorkflowDefinition("seed-" + seed, definitions, 4), now);
        var executed = new HashSet<String>();
        for (int i = 0; i < definitions.size(); i++) {
            var token = UUID.randomUUID();
            workflow = workflow.claim("worker", Duration.ofSeconds(30), token, now);
            var current = workflow;
            var claimed = current.tasks().values().stream()
                    .filter(task -> task.lease() != null && token.equals(task.lease().token())).findFirst().orElseThrow();
            assertTrue(executed.containsAll(claimed.definition().dependencies()));
            assertTrue(executed.add(claimed.definition().id()), "A task executed twice");
            workflow = workflow.start(claimed.definition().id(), token, now)
                    .succeed(claimed.definition().id(), token, Map.of(), now);
        }
        assertEquals(24, executed.size());
        assertEquals(WorkflowStatus.COMPLETED, workflow.status());
    }
}
