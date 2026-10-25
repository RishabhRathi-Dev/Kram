package io.kram.engine.domain;

import java.time.Instant;
import java.util.UUID;

/** The random token fences results from an earlier execution attempt. */
public record TaskLease(UUID token, String workerId, Instant expiresAt) { }
