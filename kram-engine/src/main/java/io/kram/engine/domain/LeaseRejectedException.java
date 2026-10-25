package io.kram.engine.domain;

public final class LeaseRejectedException extends IllegalStateException {
    public LeaseRejectedException(String message) {
        super(message);
    }
}
