package io.kram.server.scheduling;

import com.cronutils.model.CronType;
import com.cronutils.model.definition.CronDefinitionBuilder;
import com.cronutils.model.time.ExecutionTime;
import com.cronutils.parser.CronParser;
import io.kram.engine.port.out.ScheduleCalculator;
import java.time.*;

/** Library adapter for five-field UNIX cron expressions and IANA timezones. */
public final class CronScheduleCalculator implements ScheduleCalculator {
    private final CronParser parser = new CronParser(CronDefinitionBuilder.instanceDefinitionFor(CronType.UNIX));
    @Override public Instant next(String cron, ZoneId zone, Instant after) {
        var expression = parser.parse(cron); expression.validate();
        return ExecutionTime.forCron(expression).nextExecution(after.atZone(zone)).orElseThrow(() -> new IllegalArgumentException("Cron has no future execution")).toInstant();
    }
}
