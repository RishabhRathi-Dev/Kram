package io.kram.engine.domain;

import java.util.Map;

public record Compensation(String executionKey, TaskDefinition original, Map<String, String> output) {
    public Compensation { output = Map.copyOf(output); }
}
