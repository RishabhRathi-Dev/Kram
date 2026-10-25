package io.kram.engine.application;

import io.kram.engine.domain.Workflow;
import io.kram.engine.domain.WorkflowDefinition;
import io.kram.engine.port.in.TaskAssignment;
import io.kram.engine.port.in.WorkflowOperations;
import io.kram.engine.port.out.WorkflowRepository;
import java.time.Clock;
import java.time.Duration;
import java.util.ConcurrentModificationException;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.UnaryOperator;

/** Application orchestration; no knowledge of databases, transports, or frameworks. */
public final class WorkflowService implements WorkflowOperations {
    private final WorkflowRepository repository;
    private final Clock clock;

    public WorkflowService(WorkflowRepository repository, Clock clock) {
        this.repository = Objects.requireNonNull(repository);
        this.clock = Objects.requireNonNull(clock);
    }

    @Override
    public Workflow submit(WorkflowDefinition definition) {
        var workflow = Workflow.create(UUID.randomUUID(), Objects.requireNonNull(definition), clock.instant());
        if (!repository.insert(workflow)) throw new IllegalStateException("Workflow id collision");
        return workflow;
    }

    @Override
    public Workflow get(UUID id) {
        return repository.find(id).orElseThrow(() -> new NoSuchElementException("Unknown workflow: " + id));
    }

    @Override
    public Workflow tick(UUID id) {
        return update(id, workflow -> workflow.advance(clock.instant()));
    }

    @Override
    public Optional<TaskAssignment> claim(UUID id, String workerId, Duration duration) {
        UUID token = UUID.randomUUID();
        var workflow = update(id, current -> current.claim(workerId, duration, token, clock.instant()));
        return workflow.tasks().values().stream()
                .filter(task -> task.lease() != null && token.equals(task.lease().token()))
                .map(task -> new TaskAssignment(id, task.definition(), task.attempt(), task.lease())).findFirst();
    }

    @Override
    public void start(UUID id, String task, UUID token) {
        update(id, workflow -> workflow.start(task, token, clock.instant()));
    }

    @Override
    public void heartbeat(UUID id, String task, UUID token, Duration duration) {
        update(id, workflow -> workflow.heartbeat(task, token, duration, clock.instant()));
    }

    @Override
    public void complete(UUID id, String task, UUID token, Map<String, String> output) {
        update(id, workflow -> workflow.succeed(task, token, output, clock.instant()));
    }

    @Override
    public void fail(UUID id, String task, UUID token, String error) {
        update(id, workflow -> workflow.fail(task, token, error, clock.instant()));
    }

    private Workflow update(UUID id, UnaryOperator<Workflow> transition) {
        for (int attempt = 0; attempt < 64; attempt++) {
            var current = get(id);
            var next = transition.apply(current);
            if (next == current || repository.compareAndSet(current.version(), next)) return next;
        }
        throw new ConcurrentModificationException("Workflow is busy; retry operation: " + id);
    }
}
