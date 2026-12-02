package io.kram.engine.domain;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/** Advisory, credential-free migration impact calculated from a consistent repository snapshot. */
public record MigrationPreview(String definitionName, int fromRevision, int toRevision,
                               MigrationPlan migration, int instanceCount, boolean migratable,
                               List<String> blockers, List<Instance> instances) {
    public enum Action { PRESERVE, REQUEUE, RESET, REMOVE, ADD }
    public record TaskChange(String source, String target, TaskStatus before, TaskStatus after,
                             Action action, boolean leaseRevoked) { }
    public record Instance(UUID workflowId, long version, WorkflowStatus status, WorkflowStatus resultingStatus,
                           List<TaskChange> tasks, List<String> blockers, int fromRevision, int toRevision,
                           List<Integer> appliedRevisions) {
        public Instance { tasks = List.copyOf(tasks); blockers = List.copyOf(blockers); appliedRevisions = List.copyOf(appliedRevisions); }
    }
    public MigrationPreview { blockers = List.copyOf(blockers); instances = List.copyOf(instances); }

    /** Computes the real transition without persisting snapshots, events, or outbox messages. */
    public static MigrationPreview evaluate(WorkflowDefinition previous, WorkflowDefinition next,
                                            MigrationPlan mapping, Actor actor, Instant now, List<Workflow> workflows) {
        Objects.requireNonNull(actor);
        Objects.requireNonNull(now);
        var blockers = new ArrayList<String>();
        var instances = new ArrayList<Instance>();
        try { mapping.validate(previous, next); }
        catch (IllegalArgumentException invalid) { blockers.add(invalid.getMessage()); }
        if (blockers.isEmpty()) {
            for (var workflow : workflows.stream().sorted(Comparator.comparing(w -> w.id().toString())).toList()) {
                try {
                    var migrated = workflow.migrate(next, mapping, actor, now);
                    instances.add(new Instance(workflow.id(), workflow.version(), workflow.status(), migrated.status(),
                            changes(workflow, migrated, mapping), List.of(), workflow.definition().revision(), next.revision(), List.of(next.revision())));
                } catch (IllegalArgumentException | IllegalStateException invalid) {
                    instances.add(blocked(workflow, next, invalid));
                }
            }
        }
        boolean migratable = blockers.isEmpty() && instances.stream().allMatch(instance -> instance.blockers().isEmpty());
        return new MigrationPreview(next.name(), previous.revision(), next.revision(), mapping, workflows.size(),
                migratable, blockers, instances);
    }

    /** The candidate plan connects the latest catalog revision; older instances follow their saved historical routes first. */
    public static MigrationPreview evaluatePublication(WorkflowDefinition previous, WorkflowDefinition next,
                                                       MigrationPlan mapping, Actor actor, Instant now,
                                                       List<Workflow> workflows, List<DefinitionRevision> history) {
        var blockers = new ArrayList<String>();
        try {
            if (next.revision() != previous.revision() + 1) throw new IllegalArgumentException("Publication requires the next consecutive revision");
            mapping.validate(previous, next);
        } catch (IllegalArgumentException invalid) { blockers.add(invalid.getMessage()); }
        var revisions = new ArrayList<>(history);
        revisions.add(new DefinitionRevision(next, mapping, actor, now));
        var instances = new ArrayList<Instance>();
        if (blockers.isEmpty()) {
            for (var workflow : workflows.stream().sorted(Comparator.comparing(w -> w.id().toString())).toList()) {
                instances.add(evaluateRoute(workflow, next, revisions, null, actor, now));
            }
        }
        return new MigrationPreview(next.name(), previous.revision(), next.revision(), mapping, workflows.size(),
                blockers.isEmpty() && instances.stream().allMatch(instance -> instance.blockers().isEmpty()), blockers, instances);
    }

    /** Null migration means replay saved history; it must remain null in the response to retain those exact semantics. */
    public static MigrationPreview evaluateInstance(Workflow workflow, WorkflowDefinition target,
                                                    List<DefinitionRevision> history, MigrationPlan direct, Actor actor, Instant now) {
        var instance = evaluateRoute(workflow, target, history, direct, actor, now);
        return new MigrationPreview(target.name(), workflow.definition().revision(), target.revision(), direct, 1,
                instance.blockers().isEmpty(), List.of(), List.of(instance));
    }

    private static Instance evaluateRoute(Workflow workflow, WorkflowDefinition target, List<DefinitionRevision> history,
                                          MigrationPlan direct, Actor actor, Instant now) {
        try {
            var route = MigrationRoute.resolve(workflow.definition(), target, history, direct);
            var migrated = route.apply(workflow, actor, now);
            return new Instance(workflow.id(), workflow.version(), workflow.status(), migrated.status(),
                    changes(workflow, migrated, route.mapping()), List.of(), workflow.definition().revision(), target.revision(),
                    route.steps().stream().map(step -> step.definition().revision()).toList());
        } catch (IllegalArgumentException | IllegalStateException invalid) {
            return blocked(workflow, target, invalid);
        }
    }

    private static Instance blocked(Workflow workflow, WorkflowDefinition target, RuntimeException invalid) {
        return new Instance(workflow.id(), workflow.version(), workflow.status(), null, List.of(), List.of(invalid.getMessage()),
                workflow.definition().revision(), target.revision(), List.of());
    }

    private static List<TaskChange> changes(Workflow before, Workflow after, MigrationPlan mapping) {
        var changes = new ArrayList<TaskChange>();
        var mappedTargets = new java.util.HashSet<String>();
        for (var source : before.tasks().keySet().stream().sorted().toList()) {
            var old = before.tasks().get(source);
            // Compensation entries are historical runtime work, independent of definition mappings.
            String target = source.startsWith("compensate/") ? source : mapping.nodes().get(source).target();
            if (target.isEmpty()) {
                changes.add(new TaskChange(source, null, old.status(), null, Action.REMOVE, old.active()));
                continue;
            }
            mappedTargets.add(target);
            var replacement = after.tasks().get(target);
            boolean leaseRevoked = old.active() && !Objects.equals(old.lease(), replacement.lease());
            var action = !old.executionKey().equals(replacement.executionKey()) ? Action.RESET
                    : old.status() != replacement.status() || leaseRevoked ? Action.REQUEUE : Action.PRESERVE;
            changes.add(new TaskChange(source, target, old.status(), replacement.status(), action, leaseRevoked));
        }
        after.tasks().keySet().stream().filter(target -> !mappedTargets.contains(target)).sorted().forEach(target ->
                changes.add(new TaskChange(null, target, null, after.tasks().get(target).status(), Action.ADD, false)));
        return List.copyOf(changes);
    }
}
