package io.kram.engine.domain;

import java.time.Duration;
import java.util.Objects;

/** maxAttempts includes the initial execution. */
public record RetryPolicy(int maxAttempts, Duration initialDelay, double multiplier, Duration maxDelay) {
    public RetryPolicy {
        Objects.requireNonNull(initialDelay, "initialDelay");
        Objects.requireNonNull(maxDelay, "maxDelay");
        if (maxAttempts < 1 || initialDelay.isNegative() || maxDelay.compareTo(initialDelay) < 0
                || !Double.isFinite(multiplier) || multiplier < 1) {
            throw new IllegalArgumentException("Invalid retry policy");
        }
    }

    public static RetryPolicy none() {
        return new RetryPolicy(1, Duration.ZERO, 1, Duration.ZERO);
    }

    public Duration delayAfter(int attempt) {
        if (attempt < 1) throw new IllegalArgumentException("Attempt must be positive");
        if (initialDelay.isZero()) return Duration.ZERO;
        double seconds = initialDelay.toSeconds() + initialDelay.getNano() / 1_000_000_000.0;
        double cap = maxDelay.toSeconds() + maxDelay.getNano() / 1_000_000_000.0;
        double delay = Math.min(cap, seconds * Math.pow(multiplier, attempt - 1));
        long whole = (long) delay;
        return Duration.ofSeconds(whole, (long) ((delay - whole) * 1_000_000_000));
    }
}
