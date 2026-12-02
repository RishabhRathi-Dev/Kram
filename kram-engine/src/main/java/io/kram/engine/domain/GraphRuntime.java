package io.kram.engine.domain;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Durable token contexts fence join arrivals by fork visit, including nested loops. */
public record GraphRuntime(Map<String, List<Frame>> active, Map<String, Waiting> waiting, long visits) {
    public record Frame(String id, String fork, String join, Set<String> expected, String branch) {
        public Frame { expected = Set.copyOf(expected); }
    }
    public record Waiting(String join, Set<String> expected, Set<String> arrived, List<Frame> parent) {
        public Waiting { expected = Set.copyOf(expected); arrived = Set.copyOf(arrived); parent = List.copyOf(parent); }
    }
    public GraphRuntime {
        var copy = new HashMap<String, List<Frame>>();
        active.forEach((node, frames) -> copy.put(node, List.copyOf(frames)));
        active = Map.copyOf(copy);
        waiting = Map.copyOf(waiting);
    }
    public static GraphRuntime initial(String entry) { return new GraphRuntime(Map.of(entry, List.of()), Map.of(), 0); }

    public GraphRuntime route(WorkflowGraph graph, String node, String outcome) {
        var context = active.get(node);
        if (context == null) throw new IllegalStateException("No active token at " + node);
        var next = new HashMap<>(active);
        var joins = new HashMap<>(waiting);
        next.remove(node);
        if (node.equals(graph.sink())) {
            if (!next.isEmpty() || !joins.isEmpty() || !context.isEmpty()) throw new IllegalStateException("Sink reached with outstanding branches");
            return new GraphRuntime(next, joins, visits + 1);
        }
        var targets = graph.targets(node, outcome);
        String forkId = UUID.randomUUID().toString();
        var expected = new HashSet<>(targets);
        for (var target : targets) {
            var frames = new ArrayList<>(context);
            if (targets.size() > 1) frames.add(new Frame(forkId, node, graph.forkJoins().get(node), expected, target));
            arrive(next, joins, target, frames);
        }
        return new GraphRuntime(next, joins, visits + 1);
    }

    private static void arrive(Map<String, List<Frame>> active, Map<String, Waiting> waiting, String target, List<Frame> frames) {
        if (!frames.isEmpty() && frames.getLast().join().equals(target)) {
            var frame = frames.getLast();
            var parent = List.copyOf(frames.subList(0, frames.size() - 1));
            var old = waiting.getOrDefault(frame.id(), new Waiting(target, frame.expected(), Set.of(), parent));
            var arrived = new HashSet<>(old.arrived());
            if (!arrived.add(frame.branch())) throw new IllegalStateException("Duplicate branch arrival");
            if (arrived.equals(frame.expected())) {
                waiting.remove(frame.id());
                arrive(active, waiting, target, parent);
            } else waiting.put(frame.id(), new Waiting(target, frame.expected(), arrived, parent));
            return;
        }
        if (active.putIfAbsent(target, List.copyOf(frames)) != null) {
            throw new IllegalStateException("Concurrent node visits require a declared join: " + target);
        }
    }

    public GraphRuntime migrate(MigrationPlan plan, WorkflowGraph graph) {
        if (plan.resumeAt() != null) return initial(plan.resumeAt());
        var next = new HashMap<String, List<Frame>>();
        active.forEach((node, frames) -> {
            var target = mapped(plan, node);
            var context = mapFrames(plan, graph, frames);
            validateContext(target, context, graph);
            next.put(target, context);
        });
        var joins = new HashMap<String, Waiting>();
        waiting.forEach((id, value) -> {
            var join = mapped(plan, value.join());
            var parent = mapFrames(plan, graph, value.parent());
            validateContext(join, parent, graph);
            joins.put(id, new Waiting(join, mapped(plan, value.expected()), mapped(plan, value.arrived()), parent));
        });
        return new GraphRuntime(next, joins, visits);
    }

    private static List<Frame> mapFrames(MigrationPlan plan, WorkflowGraph graph, List<Frame> frames) {
        return frames.stream().map(frame -> {
            var fork = mapped(plan, frame.fork());
            var join = mapped(plan, frame.join());
            if (!join.equals(graph.forkJoins().get(fork))) throw new IllegalArgumentException("Changing active fork structure requires resumeAt");
            var expected = mapped(plan, frame.expected());
            boolean compatibleRoute = graph.edges().stream().filter(edge -> edge.from().equals(fork))
                    .map(WorkflowGraph.Edge::outcome).distinct()
                    .anyMatch(outcome -> new HashSet<>(graph.targets(fork, outcome)).equals(expected));
            if (!compatibleRoute) throw new IllegalArgumentException("Changing active fork branches requires resumeAt");
            return new Frame(frame.id(), fork, join, expected, mapped(plan, frame.branch()));
        }).toList();
    }

    /** A mapped token must still reach its innermost join before leaving its branch context. */
    private static void validateContext(String node, List<Frame> frames, WorkflowGraph graph) {
        if (frames.isEmpty()) return;
        String join = frames.getLast().join();
        var forbidden = new HashSet<String>();
        forbidden.add(graph.sink());
        frames.forEach(frame -> { forbidden.add(frame.fork()); forbidden.add(frame.join()); });
        var pending = new java.util.ArrayDeque<String>();
        var seen = new HashSet<String>();
        pending.add(node);
        while (!pending.isEmpty()) {
            String current = pending.remove();
            if (current.equals(join) || !seen.add(current)) continue;
            if (forbidden.contains(current)) throw new IllegalArgumentException("Mapped active branch escapes its join; specify resumeAt");
            graph.edges().stream().filter(edge -> edge.from().equals(current)).forEach(edge -> pending.add(edge.to()));
        }
        if (frames.size() > 1) validateContext(join, frames.subList(0, frames.size() - 1), graph);
    }

    private static Set<String> mapped(MigrationPlan plan, Set<String> nodes) {
        return nodes.stream().map(node -> mapped(plan, node)).collect(java.util.stream.Collectors.toSet());
    }

    private static String mapped(MigrationPlan plan, String node) {
        var mapping = plan.nodes().get(node);
        if (mapping == null) throw new IllegalArgumentException("Missing active graph context mapping; specify resumeAt");
        var target = mapping.target();
        if (target.isEmpty()) throw new IllegalArgumentException("Removing an active graph node requires resumeAt");
        return target;
    }
}
