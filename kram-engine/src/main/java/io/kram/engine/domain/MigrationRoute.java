package io.kram.engine.domain;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** A validated forward path through immutable definition history, or an explicitly supplied direct plan. */
public record MigrationRoute(WorkflowDefinition previous, WorkflowDefinition target, List<Step> steps,
                             MigrationPlan mapping) {
    public record Step(WorkflowDefinition definition, MigrationPlan migration) { }
    public MigrationRoute { steps = List.copyOf(steps); }

    public static MigrationRoute resolve(WorkflowDefinition previous, WorkflowDefinition target,
                                         List<DefinitionRevision> history, MigrationPlan direct) {
        if (!previous.name().equals(target.name()) || target.revision() < previous.revision()) {
            throw new IllegalArgumentException("Migration target must be a newer revision of the same workflow");
        }
        if (target.revision() == previous.revision()) {
            if (direct != null || !target.equals(previous)) throw new IllegalArgumentException("A direct migration requires a newer target revision");
            return new MigrationRoute(previous, target, List.of(), compose(previous, List.of()));
        }
        if (direct != null) {
            validateStep(previous, target, direct);
            return new MigrationRoute(previous, target, List.of(new Step(target, direct)), direct);
        }
        var byRevision = new java.util.HashMap<Integer, DefinitionRevision>();
        for (var revision : history) {
            if (revision.definition().name().equals(previous.name())) {
                if (byRevision.put(revision.definition().revision(), revision) != null) {
                    throw new IllegalArgumentException("Duplicate definition revision in migration history");
                }
            }
        }
        var steps = new ArrayList<Step>();
        var current = previous;
        while (current.revision() < target.revision()) {
            int revision = current.revision() + 1;
            var next = byRevision.get(revision);
            if (next == null || next.migration() == null) {
                throw new IllegalArgumentException("Missing migration history for revision " + revision + "; supply a direct migration plan");
            }
            validateStep(current, next.definition(), next.migration());
            steps.add(new Step(next.definition(), next.migration()));
            current = next.definition();
        }
        if (!current.equals(target)) throw new IllegalArgumentException("Migration target does not match definition history");
        return new MigrationRoute(previous, target, steps, compose(previous, steps));
    }

    public Workflow apply(Workflow workflow, Actor actor, Instant now) {
        if (!workflow.definition().equals(previous)) throw new IllegalArgumentException("Instance definition does not match migration route");
        var migrated = workflow;
        for (int index = 0; index < steps.size(); index++) {
            var step = steps.get(index);
            try {
                migrated = migrated.migrate(step.definition(), step.migration(), actor, now, index == steps.size() - 1);
            } catch (IllegalArgumentException | IllegalStateException invalid) {
                throw stepFailure(migrated.definition(), step.definition(), invalid);
            }
        }
        return migrated;
    }

    public static Workflow migrate(Workflow workflow, WorkflowDefinition target, List<DefinitionRevision> history,
                                    MigrationPlan direct, Actor actor, Instant now) {
        return resolve(workflow.definition(), target, history, direct).apply(workflow, actor, now);
    }

    private static void validateStep(WorkflowDefinition previous, WorkflowDefinition next, MigrationPlan mapping) {
        try { mapping.validate(previous, next); }
        catch (IllegalArgumentException invalid) { throw stepFailure(previous, next, invalid); }
    }

    private static IllegalArgumentException stepFailure(WorkflowDefinition previous, WorkflowDefinition next, RuntimeException invalid) {
        return new IllegalArgumentException("Migration from revision " + previous.revision() + " to revision " + next.revision()
                + " failed: " + invalid.getMessage(), invalid);
    }

    /** Lineage for reviewing final effects. Execution follows every step so intermediate invalidations are retained. */
    private static MigrationPlan compose(WorkflowDefinition previous, List<Step> steps) {
        var nodes = new LinkedHashMap<String, MigrationPlan.Node>();
        previous.tasks().forEach(task -> nodes.put(task.id(), MigrationPlan.Node.keep(task.id())));
        String resume = null;
        for (var step : steps) {
            for (var entry : new ArrayList<>(nodes.entrySet())) {
                var old = entry.getValue();
                if (old.target().isEmpty()) continue;
                var next = step.migration().nodes().get(old.target());
                nodes.put(entry.getKey(), next.target().isEmpty() ? MigrationPlan.Node.remove()
                        : new MigrationPlan.Node(next.target(), old.reset() || next.reset()));
            }
            if (step.definition().graph() == null) resume = null;
            else if (step.migration().resumeAt() != null) resume = step.migration().resumeAt();
            else if (resume != null) {
                var mapped = step.migration().nodes().get(resume);
                resume = mapped == null || mapped.target().isEmpty() ? null : mapped.target();
            }
        }
        return new MigrationPlan(Map.copyOf(nodes), resume);
    }
}
