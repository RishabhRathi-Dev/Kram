package io.kram.engine.domain;

import java.util.Set;

public final class CapacityExceededException extends RuntimeException {
    private final Set<String> alternativeTypes;

    public CapacityExceededException() { this(Set.of()); }

    public CapacityExceededException(Set<String> alternativeTypes) {
        super("Execution capacity is currently exhausted");
        this.alternativeTypes = Set.copyOf(alternativeTypes);
    }

    /** Other scheduled handler types with room at the time of rejection. A new claim must recheck capacity. */
    public Set<String> alternativeTypes() { return alternativeTypes; }
}
