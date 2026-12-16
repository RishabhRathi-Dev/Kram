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
    private record SubmissionKey(Actor actor, String key) { }
    private record Submission(UUID workflowId, WorkflowDefinition definition) { }
    private final HashMap<SubmissionKey, Submission> submissions = new HashMap<>();
    private final HashMap<UUID, Workflow> workflows = new HashMap<>();
    private final HashMap<String, List<DefinitionRevision>> definitions = new HashMap<>();
    private final HashMap<UUID, WorkflowDraft> drafts = new HashMap<>();
    private final HashMap<UUID, OutboxDelivery> outbox = new HashMap<>();
    private final HashMap<UUID, Instant> outboxAvailable = new HashMap<>();
    private final HashMap<String, WorkerRegistration> workers = new HashMap<>();
    private final HashMap<UUID, WorkflowSchedule> schedules = new HashMap<>();

    @Override
    public synchronized boolean register(WorkflowDefinition definition, Actor actor, Instant now) {
        java.util.Objects.requireNonNull(definition);
        java.util.Objects.requireNonNull(actor);
        java.util.Objects.requireNonNull(now);
        if (definition.revision() != 1) throw new IllegalArgumentException("First definition must be revision 1");
        if (definitions.containsKey(definition.name())) return false;
        definitions.put(definition.name(), List.of(new DefinitionRevision(definition, null, actor, now)));
        return true;
    }

    @Override
    public synchronized boolean insert(Workflow workflow) {
        if (workflows.containsKey(workflow.id())) return false;
        var definition = workflow.definition();
        var current = definition(definition.name());
        if (current.isEmpty()) {
            register(definition, workflow.auditTrail().getFirst().actor(), workflow.createdAt());
        } else if (!current.get().equals(definition)) {
            throw new IllegalArgumentException("Submit the current definition; updates require publication with a migration mapping");
        }
        workflows.put(workflow.id(), workflow);
        enqueue(workflow);
        return true;
    }

    @Override
    public synchronized WorkflowSubmission insertOnce(Workflow workflow, String idempotencyKey) {
        var key = new SubmissionKey(workflow.auditTrail().getFirst().actor(), idempotencyKey);
        var previous = submissions.get(key);
        if (previous != null) {
            return WorkflowSubmission.existing(workflows.get(previous.workflowId()), previous.definition(), workflow.definition());
        }
        if (!insert(workflow)) throw new IllegalStateException("Workflow id collision");
        submissions.put(key, new Submission(workflow.id(), workflow.definition()));
        return new WorkflowSubmission(workflow, true);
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
    public synchronized List<WorkflowDefinition> definitions(String after, int limit) {
        pageLimit(limit);
        return definitions.values().stream().map(revisions -> revisions.getLast().definition())
                .filter(definition -> after == null || compareNames(definition.name(), after) > 0)
                .sorted((left, right) -> compareNames(left.name(), right.name())).limit(limit).toList();
    }

    private static int compareNames(String left, String right) {
        return java.util.Arrays.compare(left.codePoints().toArray(), right.codePoints().toArray());
    }

    @Override
    public synchronized List<WorkflowDraft> drafts(UUID after, int limit) {
        pageLimit(limit);
        return drafts.values().stream().filter(draft -> after == null || draft.id().toString().compareTo(after.toString()) > 0)
                .sorted(java.util.Comparator.comparing(draft -> draft.id().toString())).limit(limit).toList();
    }

    @Override
    public synchronized Optional<WorkflowDraft> draft(UUID id) { return Optional.ofNullable(drafts.get(java.util.Objects.requireNonNull(id))); }

    @Override
    public synchronized boolean insertDraft(WorkflowDraft draft) {
        if (draft.version() != 0) throw new IllegalArgumentException("New draft must be version zero");
        return drafts.putIfAbsent(draft.id(), draft) == null;
    }

    @Override
    public synchronized boolean updateDraft(long expectedVersion, WorkflowDraft replacement) {
        if (expectedVersion < 0 || expectedVersion == Long.MAX_VALUE || replacement.version() != expectedVersion + 1) {
            throw new IllegalArgumentException("Draft version must increment");
        }
        var current = drafts.get(replacement.id());
        if (current == null || current.version() != expectedVersion) return false;
        drafts.put(replacement.id(), replacement);
        return true;
    }

    @Override
    public synchronized boolean deleteDraft(UUID id, long expectedVersion) {
        java.util.Objects.requireNonNull(id);
        if (expectedVersion < 0) throw new IllegalArgumentException("Invalid expected draft version");
        var current = drafts.get(id);
        if (current == null || current.version() != expectedVersion) return false;
        drafts.remove(id);
        return true;
    }

    private static void pageLimit(int limit) {
        if (limit < 1 || limit > 1000) throw new IllegalArgumentException("Limit must be 1..1000");
    }

    @Override
    public synchronized List<DefinitionRevision> history(String name) {
        return definitions.getOrDefault(name, List.of());
    }

    @Override
    public synchronized MigrationPreview preview(WorkflowDefinition previous, WorkflowDefinition next, MigrationPlan mapping, Actor actor, Instant now) {
        return preview(previous, next, mapping, PublicationMode.MIGRATE_ALL, actor, now);
    }

    @Override
    public synchronized MigrationPreview preview(WorkflowDefinition previous, WorkflowDefinition next, MigrationPlan mapping, PublicationMode mode, Actor actor, Instant now) {
        java.util.Objects.requireNonNull(mode);
        if (definition(previous.name()).filter(previous::equals).isEmpty()) {
            throw new java.util.ConcurrentModificationException("Definition changed; refresh and retry preview");
        }
        var instances = mode == PublicationMode.KEEP_EXISTING ? List.<Workflow>of() : workflows.values().stream().filter(workflow -> workflow.definition().name().equals(previous.name()))
                .sorted(java.util.Comparator.comparing(workflow -> workflow.id().toString())).toList();
        return MigrationPreview.evaluatePublication(previous, next, mapping, actor, now, instances, history(previous.name()));
    }

    @Override
    public synchronized boolean publish(WorkflowDefinition previous, WorkflowDefinition next, MigrationPlan mapping, Actor actor, Instant now) {
        return publish(previous, next, mapping, PublicationMode.MIGRATE_ALL, actor, now);
    }

    @Override
    public synchronized boolean publish(WorkflowDefinition previous, WorkflowDefinition next, MigrationPlan mapping, PublicationMode mode, Actor actor, Instant now) {
        java.util.Objects.requireNonNull(mode);
        if (definition(previous.name()).filter(previous::equals).isEmpty()) return false;
        if (next.revision() != previous.revision() + 1) throw new IllegalArgumentException("Publication must create the next revision");
        mapping.validate(previous, next);
        var revisions = new ArrayList<>(history(previous.name()));
        revisions.add(new DefinitionRevision(next, mapping, actor, now));
        var replacements = new HashMap<UUID, Workflow>();
        if (mode == PublicationMode.MIGRATE_ALL) {
            for (var workflow : workflows.values()) {
                if (workflow.definition().name().equals(previous.name())) {
                    replacements.put(workflow.id(), MigrationRoute.migrate(workflow, next, revisions, null, actor, now));
                }
            }
        }
        // No mutations happen until ALL migrations have passed validation.
        workflows.putAll(replacements);
        replacements.values().forEach(this::enqueue);
        definitions.put(next.name(), List.copyOf(revisions));
        return true;
    }

    @Override
    public synchronized MigrationPreview previewMigration(UUID id, int targetRevision, MigrationPlan direct, Actor actor, Instant now) {
        var current = find(id).orElseThrow(() -> new java.util.NoSuchElementException("Unknown workflow: " + id));
        var revisions = history(current.definition().name());
        var target = target(revisions, targetRevision, true);
        return MigrationPreview.evaluateInstance(current, target, revisions, direct, actor, now);
    }

    @Override
    public synchronized Workflow migrate(UUID id, long expectedVersion, int targetRevision, MigrationPlan direct, Actor actor, Instant now) {
        var current = find(id).orElseThrow(() -> new java.util.NoSuchElementException("Unknown workflow: " + id));
        if (current.version() != expectedVersion) throw new java.util.ConcurrentModificationException("Workflow changed; refresh and retry migration");
        var revisions = history(current.definition().name());
        var target = target(revisions, targetRevision, false);
        var replacement = MigrationRoute.migrate(current, target, revisions, direct, actor, now);
        if (replacement != current) {
            workflows.put(id, replacement);
            enqueue(replacement);
        }
        return replacement;
    }

    private static WorkflowDefinition target(List<DefinitionRevision> revisions, int revision, boolean allowLatest) {
        if (revision < 0 || revision == 0 && !allowLatest) throw new IllegalArgumentException("An explicit positive target revision is required");
        if (revision == 0) return revisions.getLast().definition();
        return revisions.stream().map(DefinitionRevision::definition).filter(definition -> definition.revision() == revision).findFirst()
                .orElseThrow(() -> new java.util.NoSuchElementException("Unknown target revision: " + revision));
    }

    @Override
    public synchronized boolean compareAndSet(long expected, Workflow replacement, ExecutionLimits limits) {
        var current = workflows.get(replacement.id());
        if (current == null || current.version() != expected) return false;
        if (!limits.equals(ExecutionLimits.UNLIMITED)) limits.requireCapacity(List.copyOf(workflows.values()), replacement);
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

    @Override public synchronized List<Workflow> scanWorkflows(UUID after, int limit, String name, WorkflowStatus status) {
        if (limit < 1 || limit > 1000) throw new IllegalArgumentException("Limit must be 1..1000");
        return workflows.values().stream().filter(w -> (name == null || name.equals(w.definition().name())) && (status == null || status == w.status())
                && (after == null || w.id().toString().compareTo(after.toString()) > 0)).sorted(java.util.Comparator.comparing(w -> w.id().toString())).limit(limit).toList();
    }
    @Override public synchronized List<WorkflowSchedule> schedules(UUID after, int limit) {
        if (limit < 1 || limit > 1000) throw new IllegalArgumentException("Limit must be 1..1000");
        return schedules.values().stream().filter(s -> after == null || s.id().toString().compareTo(after.toString()) > 0)
                .sorted(java.util.Comparator.comparing(s -> s.id().toString())).limit(limit).toList();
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
