package io.kram.server;

import io.kram.engine.application.WorkflowService;
import io.kram.engine.domain.RetryPolicy;
import io.kram.engine.domain.TaskDefinition;
import io.kram.engine.domain.WorkflowDefinition;
import io.kram.engine.domain.WorkflowStatus;
import io.kram.persistence.memory.InMemoryWorkflowRepository;
import io.kram.worker.execution.LocalWorker;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.ConcurrentModificationException;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;
import static org.junit.jupiter.api.Assertions.*;

@Tag("stress")
class ConcurrentWorkersIT {
    @ParameterizedTest(name = "{0} workers compete for 48 tasks")
    @ValueSource(ints = {2, 8, 16})
    @Timeout(30)
    void eachTaskExecutesOnceAndConcurrencyStaysBounded(int workerCount) throws Exception {
        var clock = Clock.fixed(Instant.parse("2026-10-25T00:00:00Z"), ZoneOffset.UTC);
        var engine = new WorkflowService(new InMemoryWorkflowRepository(), clock);
        var tasks = IntStream.range(0, 48).mapToObj(i -> new TaskDefinition("task-" + i, "work", Set.of(),
                Map.of(), Duration.ofMinutes(1), RetryPolicy.none(), i % 5)).toList();
        int concurrency = 4;
        var workflow = engine.submit(new WorkflowDefinition("stress", tasks, concurrency));
        var executions = new ConcurrentHashMap<String, AtomicInteger>();
        var active = new AtomicInteger();
        var peak = new AtomicInteger();
        var start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(workerCount)) {
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < workerCount; i++) {
                var worker = new LocalWorker(engine, "worker-" + i, Duration.ofSeconds(30), Map.of("work", context -> {
                    executions.computeIfAbsent(context.assignment().task().id(), key -> new AtomicInteger()).incrementAndGet();
                    int current = active.incrementAndGet();
                    peak.accumulateAndGet(current, Math::max);
                    try {
                        assertTrue(current <= concurrency, "Workflow concurrency limit exceeded");
                        Thread.sleep(1);
                        return Map.of();
                    } finally {
                        active.decrementAndGet();
                    }
                }));
                futures.add(pool.submit(() -> {
                    start.await();
                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
                    while (engine.get(workflow.id()).status() != WorkflowStatus.COMPLETED) {
                        if (System.nanoTime() >= deadline) throw new AssertionError("Workers stalled");
                        try {
                            if (!worker.runOnce(workflow.id())) Thread.yield();
                        } catch (ConcurrentModificationException busy) {
                            // The application port explicitly surfaces retryable contention.
                            Thread.yield();
                        }
                    }
                    return null;
                }));
            }
            start.countDown();
            for (var future : futures) future.get(20, TimeUnit.SECONDS);
        }
        assertEquals(48, executions.size());
        assertTrue(executions.values().stream().allMatch(count -> count.get() == 1));
        assertTrue(peak.get() <= concurrency);
        assertEquals(0, active.get());
        assertTrue(engine.get(workflow.id()).tasks().values().stream().allMatch(task -> task.attempt() == 1));
    }
}
