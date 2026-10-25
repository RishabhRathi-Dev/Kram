package io.kram.engine.domain;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/** Cross-instance capacity policy. Adapters evaluate this while holding their claim transaction lock. */
public record ExecutionLimits(int perWorker, Map<String, Integer> perType) {
    public static final ExecutionLimits UNLIMITED = new ExecutionLimits(Integer.MAX_VALUE, Map.of());
    public ExecutionLimits {
        perType = Map.copyOf(perType);
        if (perWorker < 1 || perType.values().stream().anyMatch(v -> v < 1)) throw new IllegalArgumentException("Positive execution limits required");
    }
    public boolean permits(List<Workflow> others, Workflow replacement) {
        var active = java.util.stream.Stream.concat(others.stream().filter(w -> !w.id().equals(replacement.id())), java.util.stream.Stream.of(replacement))
                .flatMap(w -> w.tasks().values().stream()).filter(TaskExecution::active).toList();
        if (active.stream().collect(Collectors.groupingBy(t -> t.lease().workerId(), Collectors.counting())).values().stream().anyMatch(n -> n > perWorker)) return false;
        var counts = active.stream().collect(Collectors.groupingBy(t -> t.definition().type(), Collectors.counting()));
        return perType.entrySet().stream().allMatch(e -> counts.getOrDefault(e.getKey(), 0L) <= e.getValue());
    }
}
