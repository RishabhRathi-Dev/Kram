package io.kram.engine.domain;

import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

public record TaskDefinition(String id, String type, Set<String> dependencies, Map<String, String> input,
                             Duration timeout, RetryPolicy retryPolicy, int priority) {
    public TaskDefinition {
        if (id == null || id.isBlank() || type == null || type.isBlank()) {
            throw new IllegalArgumentException("Task id and type are required");
        }
        dependencies = Set.copyOf(dependencies);
        input = Map.copyOf(input);
        Objects.requireNonNull(timeout, "timeout");
        Objects.requireNonNull(retryPolicy, "retryPolicy");
        if (timeout.isNegative() || timeout.isZero()) throw new IllegalArgumentException("Timeout must be positive");
    }
}
