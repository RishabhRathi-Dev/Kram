package io.kram.engine.port.out;

import java.time.Instant;
import java.time.ZoneId;

@FunctionalInterface
public interface ScheduleCalculator {
    Instant next(String cron, ZoneId zone, Instant after);
}
