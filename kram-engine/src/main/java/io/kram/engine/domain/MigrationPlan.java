package io.kram.engine.domain;

import java.util.HashSet;
import java.util.Map;
import java.util.stream.Collectors;

/** Every old node needs an explicit decision; an empty target means removal. */
public record MigrationPlan(Map<String, Node> nodes, String resumeAt) {
    public record Node(String target, boolean reset) {
        public Node { if (target == null) throw new IllegalArgumentException("Use empty target for removal"); }
        public static Node keep(String target) { return new Node(target, false); }
        public static Node remove() { return new Node("", false); }
    }
    public MigrationPlan { nodes = Map.copyOf(nodes); }

    public void validate(WorkflowDefinition previous, WorkflowDefinition next) {
        if (!previous.name().equals(next.name()) || next.revision() != previous.revision() + 1) {
            throw new IllegalArgumentException("Migration must connect consecutive versions of the same workflow");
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
