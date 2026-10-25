package io.kram.persistence.memory;

import io.kram.engine.domain.Workflow;
import io.kram.engine.port.out.WorkflowRepository;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/** Development adapter only. State is lost when this process stops. */
public final class InMemoryWorkflowRepository implements WorkflowRepository {
    private final ConcurrentHashMap<UUID, Workflow> workflows = new ConcurrentHashMap<>();

    @Override
    public boolean insert(Workflow workflow) {
        return workflows.putIfAbsent(workflow.id(), workflow) == null;
    }

    @Override
    public Optional<Workflow> find(UUID id) {
        return Optional.ofNullable(workflows.get(id));
    }

    @Override
    public boolean compareAndSet(long expectedVersion, Workflow replacement) {
        if (replacement.version() <= expectedVersion) throw new IllegalArgumentException("Version must increase");
        var updated = new AtomicBoolean();
        workflows.computeIfPresent(replacement.id(), (id, current) -> {
            if (current.version() != expectedVersion) return current;
            updated.set(true);
            return replacement;
        });
        return updated.get();
    }
}
