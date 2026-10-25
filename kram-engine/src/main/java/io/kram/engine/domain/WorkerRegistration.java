package io.kram.engine.domain;

import java.time.Instant;
import java.util.Set;

public record WorkerRegistration(String id, Set<String> kinds, Set<String> types, Instant expiresAt, long generation) {
    public WorkerRegistration {
        if (id == null || id.isBlank() || generation < 1 || kinds.isEmpty()) throw new IllegalArgumentException("Invalid worker registration");
        kinds = Set.copyOf(kinds); types = Set.copyOf(types);
    }
}
