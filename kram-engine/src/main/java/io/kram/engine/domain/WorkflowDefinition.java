package io.kram.engine.domain;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

public record WorkflowDefinition(String name, List<TaskDefinition> tasks, int concurrencyLimit,
                                 int revision, WorkflowGraph graph) {
    public WorkflowDefinition(String name, List<TaskDefinition> tasks, int concurrencyLimit) {
        this(name, tasks, concurrencyLimit, 1, null);
    }

    public WorkflowDefinition {
        if (name == null || name.isBlank()) throw new IllegalArgumentException("Workflow name is required");
        tasks = List.copyOf(tasks);
        if (tasks.isEmpty() || concurrencyLimit < 1 || revision < 1) throw new IllegalArgumentException("Tasks, positive concurrency and revision required");
        var byId = new HashMap<String, TaskDefinition>();
        for (var task : tasks) {
            if (task.id().startsWith("compensate/")) throw new IllegalArgumentException("Task id uses a reserved runtime namespace");
            if (byId.putIfAbsent(task.id(), task) != null) throw new IllegalArgumentException("Duplicate task: " + task.id());
        }
        for (var task : tasks) {
            if (!byId.keySet().containsAll(task.dependencies())) throw new IllegalArgumentException("Unknown dependency: " + task.id());
        }
        if (graph != null) {
            if (tasks.stream().anyMatch(t -> !t.dependencies().isEmpty())) {
                throw new IllegalArgumentException("Routed graphs use edges rather than dependency joins");
            }
            graph.validate(byId.keySet());
        }
        // Dependency joins remain DAG-only; routed graphs explicitly model cycles.
        Set<String> resolved = new HashSet<>();
        boolean progressed;
        do {
            progressed = false;
            for (var task : tasks) {
                if (!resolved.contains(task.id()) && resolved.containsAll(task.dependencies())) {
                    resolved.add(task.id());
                    progressed = true;
                }
            }
        } while (progressed);
        if (graph == null && resolved.size() != tasks.size()) throw new IllegalArgumentException("Workflow dependencies must be acyclic; use a routed graph for cycles");
    }
}
