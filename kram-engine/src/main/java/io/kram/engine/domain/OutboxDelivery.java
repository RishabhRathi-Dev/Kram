package io.kram.engine.domain;

import java.time.Instant;
import java.util.UUID;

public record OutboxDelivery(DispatchEvent event, UUID token, Instant expiresAt, int attempts) { }
