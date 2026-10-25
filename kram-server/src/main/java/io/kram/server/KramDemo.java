package io.kram.server;

import io.kram.api.workflow.WorkflowApi;
import io.kram.api.dto.WorkflowSummary;
import io.kram.engine.application.WorkflowService;
import io.kram.engine.domain.RetryPolicy;
import io.kram.engine.domain.TaskDefinition;
import io.kram.engine.domain.WorkflowDefinition;
import io.kram.persistence.memory.InMemoryWorkflowRepository;
import io.kram.worker.execution.LocalWorker;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Composition root for an infrastructure-free local demonstration. */
public final class KramDemo {
    private KramDemo() { }

    public static void main(String[] args) {
        var engine = new WorkflowService(new InMemoryWorkflowRepository(), Clock.systemUTC());
        var api = new WorkflowApi(engine);
        var worker = new LocalWorker(engine, "local-worker", Duration.ofSeconds(30),
                Map.of("echo", context -> {
                    System.out.println("Executing " + context.assignment().task().id());
                    return context.assignment().task().input();
                }));
        var definition = new WorkflowDefinition("basic-dag", List.of(
                task("validate", Set.of()), task("process-a", Set.of("validate")),
                task("process-b", Set.of("validate")), task("finalize", Set.of("process-a", "process-b"))), 2);
        var submitted = api.submit(definition);
        while (worker.runOnce(submitted.id())) { /* Drain currently available tasks. */ }
        System.out.println(WorkflowSummary.from(engine.get(submitted.id())));
    }

    private static TaskDefinition task(String id, Set<String> dependencies) {
        return new TaskDefinition(id, "echo", dependencies, Map.of("message", id), Duration.ofMinutes(1), RetryPolicy.none(), 0);
    }
}
