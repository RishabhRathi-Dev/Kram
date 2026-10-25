package io.kram.engine.domain;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

public record WorkflowDefinition(String name, List<TaskDefinition> tasks, int concurrencyLimit) {
    public WorkflowDefinition {
        if (name == null || name.isBlank()) throw new IllegalArgumentException("Workflow name is required");
        tasks = List.copyOf(tasks);
        if (tasks.isEmpty() || concurrencyLimit < 1) throw new IllegalArgumentException("Tasks and positive concurrency required");
        var byId = new HashMap<String, TaskDefinition>();
        for (var task : tasks) {
            if (byId.putIfAbsent(task.id(), task) != null) throw new IllegalArgumentException("Duplicate task: " + task.id());
        }
        for (var task : tasks) {
            if (!byId.keySet().containsAll(task.dependencies())) throw new IllegalArgumentException("Unknown dependency: " + task.id());
        }
        // Resolve topological layers without recursive stack growth; self dependencies also fail.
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
        if (resolved.size() != tasks.size()) throw new IllegalArgumentException("Workflow must be acyclic");
    }
}
