package io.kram.engine.domain;

import java.time.Instant;
import java.time.ZoneId;
import java.util.UUID;

/** Null cron means a one-shot schedule. Misfires catch up in due-time order. */
public record WorkflowSchedule(UUID id, String definitionName, String cron, String zone, Instant nextAt,
                               boolean enabled, Actor actor, long version) {
    public WorkflowSchedule {
        if (definitionName == null || definitionName.isBlank() || nextAt == null || actor == null || version < 0) throw new IllegalArgumentException("Invalid schedule");
        ZoneId.of(zone);
    }
}
