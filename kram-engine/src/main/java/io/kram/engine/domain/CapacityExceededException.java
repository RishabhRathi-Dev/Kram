package io.kram.engine.domain;

public final class CapacityExceededException extends RuntimeException {
    public CapacityExceededException() { super("Execution capacity is currently exhausted"); }
}
