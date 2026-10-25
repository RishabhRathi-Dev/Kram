package io.kram.benchmark;

import io.kram.engine.application.WorkflowService;
import io.kram.engine.domain.RetryPolicy;
import io.kram.engine.domain.TaskDefinition;
import io.kram.engine.domain.Workflow;
import io.kram.engine.domain.WorkflowDefinition;
import io.kram.engine.domain.WorkflowStatus;
import io.kram.persistence.memory.InMemoryWorkflowRepository;
import io.kram.worker.execution.LocalWorker;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Warmup;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

/** Measures local orchestration only; no network, database, or external side effects. */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(value = 2, jvmArgsAppend = {"-Xms256m", "-Xmx256m"})
public class WorkflowBenchmark {
    @State(Scope.Thread)
    public static class WorkflowState {
        @Param({"16", "128"})
        public int taskCount;
        public Instant now;
        public Clock clock;
        public WorkflowDefinition definition;
        public Workflow pending;
        public Workflow expired;

        @Setup(Level.Trial)
        public void setup() {
            now = Instant.parse("2026-10-25T00:00:00Z");
            clock = Clock.fixed(now, ZoneOffset.UTC);
            var retry = new RetryPolicy(3, Duration.ofSeconds(1), 2, Duration.ofSeconds(10));
            List<TaskDefinition> tasks = IntStream.range(0, taskCount)
                    .mapToObj(i -> new TaskDefinition("task-" + i, "noop", Set.of(), Map.of(),
                            Duration.ofMinutes(1), retry, i % 10)).toList();
            definition = new WorkflowDefinition("benchmark", tasks, 4);
            pending = Workflow.create(UUID.randomUUID(), definition, now);
            var token = UUID.randomUUID();
            expired = pending.claim("failed-worker", Duration.ofSeconds(10), token, now);
        }
    }

    @Benchmark
    public Workflow scheduleReadyTasks(WorkflowState state) {
        return state.pending.advance(state.now);
    }

    @Benchmark
    public Workflow claimTask(WorkflowState state) {
        return state.pending.claim("worker", Duration.ofSeconds(30), UUID.randomUUID(), state.now);
    }

    @Benchmark
    public Workflow recoverExpiredLease(WorkflowState state) {
        return state.expired.advance(state.now.plusSeconds(10));
    }

    @Benchmark
    @BenchmarkMode(Mode.Throughput)
    @OutputTimeUnit(TimeUnit.SECONDS)
    public Workflow executeWorkflow(WorkflowState state) {
        // Each operation has fresh storage so completed workflows do not accumulate between samples.
        var engine = new WorkflowService(new InMemoryWorkflowRepository(), state.clock);
        var workflow = engine.submit(state.definition);
        var worker = new LocalWorker(engine, "worker", Duration.ofSeconds(30), Map.of("noop", context -> Map.of()));
        for (int i = 0; i < state.taskCount; i++) {
            if (!worker.runOnce(workflow.id())) throw new IllegalStateException("Benchmark workflow stalled");
        }
        var completed = engine.get(workflow.id());
        if (completed.status() != WorkflowStatus.COMPLETED) throw new IllegalStateException("Benchmark workflow did not complete");
        return completed;
    }
}
