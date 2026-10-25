package io.kram.persistence.memory;

import io.kram.engine.domain.Workflow;
import io.kram.engine.domain.WorkflowDefinition;
import io.kram.engine.domain.DefinitionRevision;
import io.kram.engine.domain.MigrationPlan;
import io.kram.engine.domain.Actor;
import io.kram.engine.domain.*;
import io.kram.engine.port.out.RuntimeRepository;
import java.time.Duration;
import io.kram.engine.port.out.WorkflowRepository;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Development adapter only. State is lost when this process stops. */
public final class InMemoryWorkflowRepository implements RuntimeRepository {
    private final HashMap<UUID, Workflow> workflows = new HashMap<>();
    private final HashMap<String, List<DefinitionRevision>> definitions = new HashMap<>();
    private final HashMap<UUID, OutboxDelivery> outbox = new HashMap<>();
    private final HashMap<UUID, Instant> outboxAvailable = new HashMap<>();
    private final HashMap<String, WorkerRegistration> workers = new HashMap<>();
    private final HashMap<UUID, WorkflowSchedule> schedules = new HashMap<>();

    @Override
    public synchronized boolean insert(Workflow workflow) {
        if (workflows.containsKey(workflow.id())) return false;
        var definition = workflow.definition();
        var current = definition(definition.name());
        if (current.isEmpty()) {
            if (definition.revision() != 1) throw new IllegalArgumentException("First definition must be version 1");
            definitions.put(definition.name(), List.of(new DefinitionRevision(definition, null,
                    workflow.auditTrail().getFirst().actor(), workflow.createdAt())));
        } else if (!current.get().equals(definition)) {
            throw new IllegalArgumentException("Submit the current definition; updates require publication with a migration mapping");
        }
        workflows.put(workflow.id(), workflow);
        enqueue(workflow);
        return true;
    }

    @Override
    public synchronized Optional<Workflow> find(UUID id) {
        return Optional.ofNullable(workflows.get(id));
    }

    @Override
    public synchronized boolean compareAndSet(long expectedVersion, Workflow replacement) {
        if (replacement.version() <= expectedVersion) throw new IllegalArgumentException("Version must increase");
        var current = workflows.get(replacement.id());
        if (current == null || current.version() != expectedVersion) return false;
        if (!current.definition().equals(replacement.definition())) {
            throw new IllegalArgumentException("Definition changes require atomic publication");
        }
        if (replacement.auditTrail().size() < current.auditTrail().size()
                || !replacement.auditTrail().subList(0, current.auditTrail().size()).equals(current.auditTrail())) {
            throw new IllegalArgumentException("Audit history is append-only");
        }
        workflows.put(replacement.id(), replacement);
        enqueue(replacement);
        return true;
    }

    @Override
    public synchronized Optional<WorkflowDefinition> definition(String name) {
        var revisions = definitions.get(name);
        return revisions == null ? Optional.empty() : Optional.of(revisions.getLast().definition());
    }

    @Override
    public synchronized List<DefinitionRevision> history(String name) {
        return definitions.getOrDefault(name, List.of());
    }

    @Override
    public synchronized boolean publish(WorkflowDefinition previous, WorkflowDefinition next, MigrationPlan mapping, Actor actor, Instant now) {
        if (definition(previous.name()).filter(previous::equals).isEmpty()) return false;
        mapping.validate(previous, next);
        var replacements = new HashMap<UUID, Workflow>();
        for (var workflow : workflows.values()) {
            if (workflow.definition().name().equals(previous.name())) {
                replacements.put(workflow.id(), workflow.migrate(next, mapping, actor, now));
            }
        }
        var revisions = new ArrayList<>(history(previous.name()));
        revisions.add(new DefinitionRevision(next, mapping, actor, now));
        // No mutations happen until ALL migrations have passed validation.
        workflows.putAll(replacements);
        replacements.values().forEach(this::enqueue);
        definitions.put(next.name(), List.copyOf(revisions));
        return true;
    }

    @Override
    public synchronized boolean compareAndSet(long expected, Workflow replacement, ExecutionLimits limits) {
        var current = workflows.get(replacement.id());
        if (current == null || current.version() != expected) return false;
        if (!limits.permits(List.copyOf(workflows.values()), replacement)) throw new CapacityExceededException();
        return compareAndSet(expected, replacement);
    }

    private void enqueue(Workflow workflow) {
        var id = UUID.nameUUIDFromBytes((workflow.id() + "/" + workflow.version()).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        var at = workflow.auditTrail().getLast().at();
        outbox.putIfAbsent(id, new OutboxDelivery(new DispatchEvent(id, workflow.id(), workflow.version(), at), null, at, 0));
        outboxAvailable.putIfAbsent(id, at);
    }

    @Override public synchronized List<Workflow> scanActive(UUID after, int limit) {
        if (limit < 1 || limit > 1000) throw new IllegalArgumentException("Limit must be 1..1000");
        return workflows.values().stream().filter(w -> !w.terminal() && (after == null || w.id().toString().compareTo(after.toString()) > 0))
                .sorted(java.util.Comparator.comparing(w -> w.id().toString())).limit(limit).toList();
    }

    @Override public synchronized List<OutboxDelivery> leaseOutbox(int limit, Duration duration, Instant now) {
        var leased = new ArrayList<OutboxDelivery>();
        for (var entry : outbox.entrySet()) {
            if (leased.size() >= limit) break;
            var old = entry.getValue();
            if (now.isBefore(outboxAvailable.get(entry.getKey())) || old.token() != null && now.isBefore(old.expiresAt())) continue;
            var next = new OutboxDelivery(old.event(), UUID.randomUUID(), now.plus(duration), old.attempts() + 1);
            entry.setValue(next); leased.add(next);
        }
        return List.copyOf(leased);
    }
    @Override public synchronized OutboxStats outboxStats() {
        return new OutboxStats(outbox.size(), outbox.values().stream().map(d -> d.event().at()).min(java.util.Comparator.naturalOrder()).orElse(null));
    }
    @Override public synchronized boolean acknowledgeOutbox(UUID id, UUID token, Instant now) {
        var old = outbox.get(id);
        if (old == null || !token.equals(old.token()) || !now.isBefore(old.expiresAt())) return false;
        outbox.remove(id); outboxAvailable.remove(id); return true;
    }
    @Override public synchronized boolean retryOutbox(UUID id, UUID token, Instant nextAt, String error, Instant now) {
        var old = outbox.get(id);
        if (old == null || !token.equals(old.token()) || !now.isBefore(old.expiresAt())) return false;
        outbox.put(id, new OutboxDelivery(old.event(), null, nextAt, old.attempts())); outboxAvailable.put(id, nextAt); return true;
    }
    @Override public synchronized boolean saveWorker(WorkerRegistration worker, long expectedGeneration) {
        var old = workers.get(worker.id());
        if (old == null ? expectedGeneration != 0 : old.generation() != expectedGeneration) return false;
        workers.put(worker.id(), worker); return true;
    }
    @Override public synchronized Optional<WorkerRegistration> worker(String id) { return Optional.ofNullable(workers.get(id)); }
    @Override public synchronized List<WorkerRegistration> workers(Instant now) { return workers.values().stream().filter(w -> now.isBefore(w.expiresAt())).toList(); }
    @Override public synchronized boolean saveSchedule(WorkflowSchedule schedule, long expected) {
        var old = schedules.get(schedule.id());
        if (old == null ? expected != -1 : old.version() != expected) return false;
        if (schedule.version() != expected + 1) throw new IllegalArgumentException("Schedule version must increment");
        schedules.put(schedule.id(), schedule); return true;
    }
    @Override public synchronized Optional<WorkflowSchedule> schedule(UUID id) { return Optional.ofNullable(schedules.get(id)); }
    @Override public synchronized List<WorkflowSchedule> dueSchedules(Instant now, int limit) {
        return schedules.values().stream().filter(s -> s.enabled() && !s.nextAt().isAfter(now))
                .sorted(java.util.Comparator.comparing(WorkflowSchedule::nextAt)).limit(limit).toList();
    }
    @Override public synchronized boolean fireSchedule(WorkflowSchedule expected, WorkflowSchedule next, Workflow instance) {
        if (!expected.equals(schedules.get(expected.id()))) return false;
        if (!insert(instance)) return false;
        schedules.put(next.id(), next); return true;
    }
    @Override public boolean healthy() { return true; }
}
