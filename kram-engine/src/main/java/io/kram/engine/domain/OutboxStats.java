package io.kram.engine.domain;

import java.time.Instant;

public record OutboxStats(long pending, Instant oldest) { }
