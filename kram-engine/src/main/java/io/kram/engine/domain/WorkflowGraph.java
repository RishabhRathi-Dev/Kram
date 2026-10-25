package io.kram.engine.domain;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Structured forks have a matching join and can be nested within loops. */
public record WorkflowGraph(String entry, String sink, List<Edge> edges, Map<String, String> forkJoins, long maxVisits) {
    public WorkflowGraph(String entry, String sink, List<Edge> edges) { this(entry, sink, edges, Map.of(), 10_000); }
    public WorkflowGraph(String entry, String sink, List<Edge> edges, Map<String, String> forkJoins) {
        this(entry, sink, edges, forkJoins, 10_000);
    }
    public record Edge(String from, String outcome, String to) {
        public Edge {
            if (from == null || from.isBlank() || to == null || to.isBlank()
                    || outcome == null || outcome.isBlank()) throw new IllegalArgumentException("Invalid edge");
        }
    }

    public WorkflowGraph {
        edges = List.copyOf(edges);
        forkJoins = Map.copyOf(forkJoins);
        if (maxVisits < 1) throw new IllegalArgumentException("Positive graph visit limit required");
    }

    public void validate(Set<String> nodes) {
        if (!nodes.contains(entry) || !nodes.contains(sink)) throw new IllegalArgumentException("Unknown entry or sink");
        var routes = new HashSet<List<String>>();
        for (var edge : edges) {
            if (!nodes.contains(edge.from()) || !nodes.contains(edge.to()) || edge.from().equals(sink)) {
                throw new IllegalArgumentException("Unknown edge endpoint or outgoing edge from sink");
            }
            if (!routes.add(List.of(edge.from(), edge.outcome(), edge.to()))) throw new IllegalArgumentException("Duplicate edge");
            if (edges.stream().filter(e -> e.from().equals(edge.from()) && e.outcome().equals(edge.outcome())).count() > 1
                    && !forkJoins.containsKey(edge.from())) throw new IllegalArgumentException("Parallel routes require an explicit join");
        }
        forkJoins.forEach((fork, join) -> {
            if (!nodes.contains(fork) || !nodes.contains(join) || fork.equals(join) || fork.equals(sink)) {
                throw new IllegalArgumentException("Invalid fork/join pair");
            }
            // A branch must reach its join before reaching the sink or looping to its fork.
            for (var edge : edges.stream().filter(e -> e.from().equals(fork)).toList()) {
                var pending = new java.util.ArrayDeque<String>();
                var seen = new HashSet<String>();
                pending.add(edge.to());
                while (!pending.isEmpty()) {
                    var node = pending.remove();
                    if (node.equals(join) || !seen.add(node)) continue;
                    if (node.equals(sink) || node.equals(fork)) throw new IllegalArgumentException("Branch escapes its declared join");
                    edges.stream().filter(e -> e.from().equals(node)).forEach(e -> pending.add(e.to()));
                }
            }
        });
        if (!reachable(entry, false).containsAll(nodes)) throw new IllegalArgumentException("Unreachable node");
        if (!reachable(sink, true).containsAll(nodes)) throw new IllegalArgumentException("Every node must have a path to sink");
    }

    private Set<String> reachable(String start, boolean reverse) {
        var reached = new HashSet<String>();
        reached.add(start);
        boolean changed;
        do {
            changed = false;
            for (var edge : edges) {
                if (reached.contains(reverse ? edge.to() : edge.from())) {
                    changed |= reached.add(reverse ? edge.from() : edge.to());
                }
            }
        } while (changed);
        return reached;
    }

    public String next(String from, String outcome) {
        var targets = targets(from, outcome);
        if (targets.size() != 1) throw new IllegalStateException("Route is a parallel fork");
        return targets.getFirst();
    }

    public List<String> targets(String from, String outcome) {
        var targets = edges.stream().filter(e -> e.from().equals(from) && e.outcome().equals(outcome)).map(Edge::to).toList();
        if (targets.isEmpty()) throw new IllegalArgumentException("No route for " + from + ": " + outcome);
        return targets;
    }
}
