package io.kram.engine.domain;

import java.util.HashSet;
import java.util.Map;
import java.util.LinkedHashMap;
import java.util.stream.Collectors;

/** Every old node needs an explicit decision; an empty target means removal. */
public record MigrationPlan(Map<String, Node> nodes, String resumeAt) {
    public record Node(String target, boolean reset) {
        public Node { if (target == null) throw new IllegalArgumentException("Use empty target for removal"); }
        public static Node keep(String target) { return new Node(target, false); }
        public static Node reset(String target) { return new Node(target, true); }
        public static Node remove() { return new Node("", false); }
    }
    public MigrationPlan { nodes = Map.copyOf(nodes); }

    /** Conservative starting point for review: only identical same-id tasks keep results. */
    public static MigrationPlan suggest(WorkflowDefinition previous, WorkflowDefinition next) {
        var targets = next.tasks().stream().collect(Collectors.toMap(TaskDefinition::id, task -> task));
        var mapping = new LinkedHashMap<String, Node>();
        for (var old : previous.tasks()) {
            var replacement = targets.get(old.id());
            mapping.put(old.id(), replacement == null ? Node.remove()
                    : old.equals(replacement) ? Node.keep(old.id()) : Node.reset(old.id()));
        }
        return new MigrationPlan(mapping, null);
    }

    public void validate(WorkflowDefinition previous, WorkflowDefinition next) {
        if (!previous.name().equals(next.name()) || next.revision() <= previous.revision()) {
            throw new IllegalArgumentException("Migration must move forward within the same workflow");
        }
        var oldIds = previous.tasks().stream().map(TaskDefinition::id).collect(Collectors.toSet());
        var newIds = next.tasks().stream().map(TaskDefinition::id).collect(Collectors.toSet());
        if (!nodes.keySet().equals(oldIds)) throw new IllegalArgumentException("Mapping must cover exactly all previous tasks");
        var targets = new HashSet<String>();
        for (var node : nodes.values()) {
            if (!node.target().isEmpty() && (!newIds.contains(node.target()) || !targets.add(node.target()))) {
                throw new IllegalArgumentException("Unknown or duplicate migration target: " + node.target());
            }
        }
        if (resumeAt != null && (next.graph() == null || !newIds.contains(resumeAt))) {
            throw new IllegalArgumentException("Resume node must belong to the new routed graph");
        }
        if (previous.graph() == null && next.graph() != null && resumeAt == null) {
            throw new IllegalArgumentException("Changing to routed execution requires an explicit resume node");
        }
    }
}
