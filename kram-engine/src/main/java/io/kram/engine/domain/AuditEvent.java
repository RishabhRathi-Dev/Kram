package io.kram.engine.domain;

import java.time.Instant;
import java.util.Map;

/** Stored atomically with state; contains no lease credentials. */
public record AuditEvent(long sequence, Instant at, Actor actor, String action,
                         String taskId, int definitionVersion, Map<String, String> details) {
    public AuditEvent { details = Map.copyOf(details); }
}
