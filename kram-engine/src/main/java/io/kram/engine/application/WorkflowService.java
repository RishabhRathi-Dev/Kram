package io.kram.engine.application;

import io.kram.engine.domain.Workflow;
import io.kram.engine.domain.WorkflowSubmission;
import io.kram.engine.domain.WorkflowDefinition;
import io.kram.engine.domain.Actor;
import io.kram.engine.domain.DefinitionRevision;
import io.kram.engine.domain.WorkflowDraft;
import io.kram.engine.domain.MigrationPlan;
import io.kram.engine.domain.MigrationPreview;
import io.kram.engine.domain.PublicationMode;
import io.kram.engine.domain.ExecutionLimits;
import io.kram.engine.domain.CapacityExceededException;
import io.kram.engine.port.out.WorkflowObserver;
import io.kram.engine.port.in.TaskAssignment;
import io.kram.engine.port.in.WorkflowOperations;
import io.kram.engine.port.out.WorkflowRepository;
import java.time.Clock;
import java.time.Duration;
import java.util.ConcurrentModificationException;
import java.util.Map;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Set;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.UnaryOperator;

/** Application orchestration; no knowledge of databases, transports, or frameworks. */
public final class WorkflowService implements WorkflowOperations {
    private final WorkflowRepository repository;
    private final Clock clock;
    private final ExecutionLimits limits;
    private final WorkflowObserver observer;

    public WorkflowService(WorkflowRepository repository, Clock clock) {
        this(repository, clock, ExecutionLimits.UNLIMITED, WorkflowObserver.NONE);
    }

    public WorkflowService(WorkflowRepository repository, Clock clock, ExecutionLimits limits, WorkflowObserver observer) {
        this.repository = Objects.requireNonNull(repository);
        this.clock = Objects.requireNonNull(clock);
        this.limits = Objects.requireNonNull(limits);
        this.observer = Objects.requireNonNull(observer);
    }

    @Override
    public Workflow submit(WorkflowDefinition definition) {
        return submit(definition, Actor.SYSTEM);
    }

    @Override
    public Workflow submit(WorkflowDefinition definition, Actor actor) {
        var workflow = Workflow.create(UUID.randomUUID(), Objects.requireNonNull(definition), clock.instant(), Objects.requireNonNull(actor));
        if (!repository.insert(workflow)) throw new IllegalStateException("Workflow id collision");
        observed(null, workflow, "SUBMITTED");
        return workflow;
    }

    @Override
    public WorkflowSubmission submit(WorkflowDefinition definition, Actor actor, String idempotencyKey) {
        if (idempotencyKey == null || !idempotencyKey.matches("[A-Za-z0-9._:-]{1,128}")) {
            throw new IllegalArgumentException("Invalid idempotency key");
        }
        var workflow = Workflow.create(UUID.randomUUID(), Objects.requireNonNull(definition), clock.instant(), Objects.requireNonNull(actor));
        var result = repository.insertOnce(workflow, idempotencyKey);
        if (result.created()) observed(null, workflow, "SUBMITTED");
        return result;
    }

    @Override
    public WorkflowDefinition register(WorkflowDefinition definition, Actor actor) {
        Objects.requireNonNull(definition);
        Objects.requireNonNull(actor);
        if (definition.revision() != 1) throw new IllegalArgumentException("First definition must be revision 1");
        if (!repository.register(definition, actor, clock.instant())) {
            throw new ConcurrentModificationException("Definition already exists; publish a new revision to change it");
        }
        return definition;
    }

    @Override
    public List<WorkflowDefinition> definitions(String after, int limit) {
        pageLimit(limit);
        return repository.definitions(after, limit);
    }

    @Override
    public WorkflowDefinition definition(String name) {
        return repository.definition(Objects.requireNonNull(name))
                .orElseThrow(() -> new NoSuchElementException("Unknown definition: " + name));
    }

    @Override
    public List<WorkflowDraft> drafts(UUID after, int limit) {
        pageLimit(limit);
        return repository.drafts(after, limit);
    }

    @Override
    public WorkflowDraft draft(UUID id) {
        return repository.draft(Objects.requireNonNull(id))
                .orElseThrow(() -> new NoSuchElementException("Unknown draft: " + id));
    }

    @Override
    public WorkflowDraft createDraft(String name, String definitionJson, String editorJson, Actor actor) {
        var draft = new WorkflowDraft(UUID.randomUUID(), name, definitionJson, editorJson, 0, actor, clock.instant());
        if (!repository.insertDraft(draft)) throw new IllegalStateException("Draft id collision");
        return draft;
    }

    @Override
    public WorkflowDraft updateDraft(UUID id, long expectedVersion, String name, String definitionJson, String editorJson, Actor actor) {
        if (expectedVersion < 0 || expectedVersion == Long.MAX_VALUE) throw new IllegalArgumentException("Invalid expected draft version");
        var replacement = new WorkflowDraft(id, name, definitionJson, editorJson, expectedVersion + 1, actor, clock.instant());
        draft(id);
        if (!repository.updateDraft(expectedVersion, replacement)) {
            throw new ConcurrentModificationException("Draft changed; reload before saving");
        }
        return replacement;
    }

    @Override
    public void deleteDraft(UUID id, long expectedVersion, Actor actor) {
        Objects.requireNonNull(actor);
        if (expectedVersion < 0) throw new IllegalArgumentException("Invalid expected draft version");
        draft(id);
        if (!repository.deleteDraft(id, expectedVersion)) {
            throw new ConcurrentModificationException("Draft changed; reload before deleting");
        }
    }

    private static void pageLimit(int limit) {
        if (limit < 1 || limit > 1000) throw new IllegalArgumentException("Limit must be 1..1000");
    }

    @Override
    public WorkflowDefinition publish(WorkflowDefinition definition, MigrationPlan mapping, Actor actor) {
        return publish(definition, mapping, PublicationMode.MIGRATE_ALL, actor);
    }

    @Override
    public WorkflowDefinition publish(WorkflowDefinition definition, MigrationPlan mapping, PublicationMode mode, Actor actor) {
        Objects.requireNonNull(mapping, "Every new version requires a migration mapping");
        Objects.requireNonNull(actor);
        Objects.requireNonNull(mode);
        var previous = repository.definition(definition.name()).orElseThrow(() -> new NoSuchElementException("Unknown definition"));
        if (definition.revision() != previous.revision() + 1) throw new IllegalArgumentException("Publication requires the next consecutive revision");
        mapping.validate(previous, definition);
        if (!repository.publish(previous, definition, mapping, mode, actor, clock.instant())) {
            throw new ConcurrentModificationException("Definition changed; refresh and retry publication");
        }
        return definition;
    }

    @Override
    public List<DefinitionRevision> history(String name) { return repository.history(name); }

    @Override
    public MigrationPreview preview(WorkflowDefinition definition, MigrationPlan mapping, Actor actor) {
        return preview(definition, mapping, PublicationMode.MIGRATE_ALL, actor);
    }

    @Override
    public MigrationPreview preview(WorkflowDefinition definition, MigrationPlan mapping, PublicationMode mode, Actor actor) {
        Objects.requireNonNull(definition);
        Objects.requireNonNull(actor);
        Objects.requireNonNull(mode);
        var previous = repository.definition(definition.name()).orElseThrow(() -> new NoSuchElementException("Unknown definition"));
        return repository.preview(previous, definition, mapping == null ? MigrationPlan.suggest(previous, definition) : mapping,
                mode, actor, clock.instant());
    }

    @Override
    public MigrationPreview previewMigration(UUID id, int targetRevision, MigrationPlan mapping, Actor actor) {
        if (targetRevision < 0) throw new IllegalArgumentException("Target revision must be zero (latest) or positive");
        return repository.previewMigration(Objects.requireNonNull(id), targetRevision, mapping, Objects.requireNonNull(actor), clock.instant());
    }

    @Override
    public Workflow migrate(UUID id, long expectedVersion, int targetRevision, MigrationPlan mapping, Actor actor) {
        if (expectedVersion < 0 || targetRevision < 1) throw new IllegalArgumentException("Expected version and explicit target revision are required");
        return repository.migrate(Objects.requireNonNull(id), expectedVersion, targetRevision, mapping, Objects.requireNonNull(actor), clock.instant());
    }

    @Override
    public Workflow get(UUID id) {
        return repository.find(id).orElseThrow(() -> new NoSuchElementException("Unknown workflow: " + id));
    }

    @Override
    public Workflow tick(UUID id) {
        return update(id, workflow -> workflow.advance(clock.instant()), Actor.SYSTEM, "TICK", null, Map.of());
    }

    @Override
    public Optional<TaskAssignment> claim(UUID id, String workerId, Duration duration) {
        return claim(id, new Actor("machine", workerId), Set.of("machine"), Set.of(), duration);
    }

    @Override
    public Optional<TaskAssignment> claim(UUID id, Actor actor, Set<String> kinds, Set<String> types, Duration duration) {
        var acceptedKinds = Set.copyOf(kinds);
        var remainingTypes = Set.copyOf(types);
        UUID token = UUID.randomUUID();
        Workflow workflow;
        while (true) {
            var acceptedTypes = remainingTypes;
            try {
                workflow = update(id, current -> current.claim(actor.id(), acceptedKinds, acceptedTypes, duration, token, clock.instant()),
                        actor, "CLAIMED", null, Map.of("receipt", Workflow.receipt(token)));
                break;
            } catch (CapacityExceededException full) {
                // Empty means wildcard only for the initial request. Each retry must narrow the candidates.
                var alternatives = new java.util.HashSet<>(full.alternativeTypes());
                if (!acceptedTypes.isEmpty()) alternatives.retainAll(acceptedTypes);
                if (alternatives.isEmpty() || alternatives.equals(acceptedTypes)) return Optional.empty();
                remainingTypes = alternatives;
            }
        }
        return workflow.tasks().values().stream()
                .filter(task -> task.lease() != null && token.equals(task.lease().token()))
                .map(task -> new TaskAssignment(id, task.definition(), task.attempt(), task.lease(), task.executionKey())).findFirst();
    }

    @Override
    public void start(UUID id, String task, UUID token) {
        update(id, workflow -> workflow.start(task, token, clock.instant()), owner(id, token), "STARTED", task, Map.of());
    }

    @Override
    public void heartbeat(UUID id, String task, UUID token, Duration duration) {
        update(id, workflow -> workflow.heartbeat(task, token, duration, clock.instant()), owner(id, token), "HEARTBEAT", task, Map.of());
    }

    @Override
    public void complete(UUID id, String task, UUID token, Map<String, String> output) {
        complete(id, task, token, output, "default");
    }

    @Override
    public void complete(UUID id, String task, UUID token, Map<String, String> output, String outcome) {
        var details = new LinkedHashMap<String, String>();
        output.forEach((key, value) -> details.put("output." + key, value));
        details.put("outcome", Objects.requireNonNull(outcome));
        details.put("receipt", Workflow.receipt(token));
        update(id, workflow -> workflow.succeed(task, token, output, outcome, clock.instant()), owner(id, token), "COMPLETED", task, details);
    }

    @Override
    public void fail(UUID id, String task, UUID token, String error) {
        update(id, workflow -> workflow.fail(task, token, error, clock.instant()), owner(id, token), "FAILED", task, Map.of("error", error));
    }

    @Override
    public Workflow cancel(UUID id, Actor actor) {
        return update(id, workflow -> workflow.cancel(clock.instant()), actor, "CANCELLED", null, Map.of());
    }

    @Override
    public Workflow replay(UUID id, Actor actor) {
        var original = get(id);
        if (!original.terminal()) throw new IllegalStateException("Only terminal workflows may be replayed");
        var definition = repository.definition(original.definition().name()).orElse(original.definition());
        var workflow = Workflow.create(UUID.randomUUID(), definition, clock.instant(), actor);
        var events = new java.util.ArrayList<>(workflow.auditTrail());
        events.add(new io.kram.engine.domain.AuditEvent(2, clock.instant(), actor, "REPLAYED", null, definition.revision(), Map.of("originalWorkflowId", id.toString())));
        workflow = new Workflow(workflow.id(), definition, workflow.status(), workflow.tasks(), workflow.createdAt(), workflow.version(),
                events, workflow.cursor(), workflow.graphRuntime(), workflow.compensationLog());
        if (!repository.insert(workflow)) throw new IllegalStateException("Workflow id collision");
        observed(null, workflow, "SUBMITTED");
        return workflow;
    }

    private Actor owner(UUID id, UUID token) {
        var receipt = Workflow.receipt(token);
        return get(id).auditTrail().stream().filter(e -> e.action().equals("CLAIMED")
                && receipt.equals(e.details().get("receipt"))).map(e -> e.actor()).findFirst()
                .orElse(Actor.SYSTEM);
    }

    private Workflow update(UUID id, UnaryOperator<Workflow> transition, Actor actor, String action, String task, Map<String, String> details) {
        for (int attempt = 0; attempt < 64; attempt++) {
            var current = get(id);
            var eventDetails = new LinkedHashMap<>(details);
            if (task != null && current.tasks().containsKey(task)) {
                var execution = current.tasks().get(task);
                eventDetails.put("executionKey", execution.executionKey());
                eventDetails.put("attempt", Integer.toString(execution.attempt()));
            }
            var next = transition.apply(current).audited(current, actor, action, task, clock.instant(), eventDetails);
            if (next == current) return next;
            if (repository.compareAndSet(current.version(), next, action.equals("CLAIMED") ? limits : ExecutionLimits.UNLIMITED)) {
                observed(current, next, action);
                return next;
            }
        }
        throw new ConcurrentModificationException("Workflow is busy; retry operation: " + id);
    }

    private void observed(Workflow before, Workflow after, String action) {
        try { observer.transitioned(before, after, action); }
        catch (RuntimeException failure) { System.getLogger(getClass().getName()).log(System.Logger.Level.WARNING, "Metrics observer failed", failure); }
    }
}
