package io.kram.engine.domain;

import java.time.Instant;
import java.util.UUID;

/** A durable wakeup, never a task lease or an authorization credential. */
public record DispatchEvent(UUID id, UUID workflowId, long version, Instant at) { }
