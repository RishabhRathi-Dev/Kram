package io.kram.engine.domain;

import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

public record TaskDefinition(String id, String type, Set<String> dependencies, Map<String, String> input,
                             Duration timeout, RetryPolicy retryPolicy, int priority, String kind, String compensationType) {
    public TaskDefinition(String id, String type, Set<String> dependencies, Map<String, String> input,
                          Duration timeout, RetryPolicy retryPolicy, int priority, String kind) {
        this(id, type, dependencies, input, timeout, retryPolicy, priority, kind, null);
    }
    public TaskDefinition(String id, String type, Set<String> dependencies, Map<String, String> input,
                          Duration timeout, RetryPolicy retryPolicy, int priority) {
        this(id, type, dependencies, input, timeout, retryPolicy, priority, "machine", null);
    }

    public TaskDefinition {
        if (id == null || id.isBlank() || type == null || type.isBlank() || kind == null || kind.isBlank()) {
            throw new IllegalArgumentException("Task id, type and kind are required");
        }
        dependencies = Set.copyOf(dependencies);
        input = Map.copyOf(input);
        Objects.requireNonNull(timeout, "timeout");
        Objects.requireNonNull(retryPolicy, "retryPolicy");
        if (compensationType != null && compensationType.isBlank()) throw new IllegalArgumentException("Compensation type cannot be blank");
        if (timeout.isNegative() || timeout.isZero()) throw new IllegalArgumentException("Timeout must be positive");
    }
}
