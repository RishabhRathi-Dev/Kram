package io.kram.server;

import io.kram.engine.application.*;
import io.kram.engine.domain.*;
import io.kram.persistence.memory.InMemoryWorkflowRepository;
import io.kram.server.messaging.OutboxDispatcher;
import io.kram.server.scheduling.CronScheduleCalculator;
import org.junit.jupiter.api.Test;
import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

class RuntimeOperationsIT {
    @Test void failedPublicationRetriesAfterBackoffWithoutLosingOutboxState() {
        var repository = new InMemoryWorkflowRepository(); var clock = new MutableClock(); var engine = new WorkflowService(repository, clock);
        engine.submit(new WorkflowDefinition("outbox", List.of(GraphWorkflowIT.task("task", "machine")), 1));
        var attempts = new AtomicInteger();
        var publisher = new OutboxDispatcher(repository, message -> { if (attempts.incrementAndGet() == 1) throw new IllegalStateException("broker unavailable"); }, "work", clock);
        publisher.runOnce(); assertEquals(1, attempts.get());
        publisher.runOnce(); assertEquals(1, attempts.get());
        clock.now = clock.now.plusSeconds(2); publisher.runOnce(); assertEquals(2, attempts.get());
        assertTrue(repository.leaseOutbox(10, Duration.ofMinutes(1), clock.instant()).isEmpty());
    }

    @Test void cronUsesTimezoneAndDurableScheduleFiringCatchesUp() {
        var calculator = new CronScheduleCalculator();
        var next = calculator.next("0 9 * * *", ZoneId.of("Asia/Kolkata"), Instant.parse("2026-10-25T00:00:00Z"));
        assertEquals(Instant.parse("2026-10-25T03:30:00Z"), next);
        assertThrows(IllegalArgumentException.class, () -> calculator.next("invalid", ZoneOffset.UTC, Instant.now()));
        var repository = new InMemoryWorkflowRepository(); var clock = new MutableClock(); var engine = new WorkflowService(repository, clock);
        engine.submit(new WorkflowDefinition("cron", List.of(GraphWorkflowIT.task("task", "machine")), 1));
        var runtime = new RuntimeService(repository, engine, calculator, clock);
        var schedule = runtime.schedule("cron", "* * * * *", "UTC", clock.now.minusSeconds(120), Actor.SYSTEM);
        runtime.tickBatch(); runtime.tickBatch(); runtime.tickBatch();
        assertEquals(3, repository.schedule(schedule.id()).orElseThrow().version());
        assertTrue(repository.schedule(schedule.id()).orElseThrow().nextAt().isAfter(clock.now));
        assertEquals(4, repository.scanActive(null, 100).size());
    }
    private static final class MutableClock extends Clock {
        private Instant now = Instant.parse("2026-10-25T00:00:00Z");
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return now; }
    }
}
