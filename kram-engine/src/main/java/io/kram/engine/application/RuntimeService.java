package io.kram.engine.application;

import io.kram.engine.domain.*;
import io.kram.engine.port.in.*;
import io.kram.engine.port.out.*;
import java.time.*;
import java.util.*;

/** Durable schedules and worker membership policy; no thread pools, JDBC, cron library or transport. */
public final class RuntimeService implements RuntimeOperations {
    private final RuntimeRepository repository;
    private final WorkflowOperations workflows;
    private final ScheduleCalculator calculator;
    private final Clock clock;
    private final WorkflowObserver observer;
    private UUID scanCursor;

    public RuntimeService(RuntimeRepository repository, WorkflowOperations workflows, ScheduleCalculator calculator, Clock clock) {
        this(repository, workflows, calculator, clock, WorkflowObserver.NONE);
    }
    public RuntimeService(RuntimeRepository repository, WorkflowOperations workflows, ScheduleCalculator calculator, Clock clock, WorkflowObserver observer) {
        this.repository = repository; this.workflows = workflows; this.calculator = calculator; this.clock = clock;
        this.observer = observer;
    }

    @Override public WorkerRegistration register(String id, Set<String> kinds, Set<String> types, Duration lifetime) {
        positive(lifetime);
        for (int attempt = 0; attempt < 64; attempt++) {
            long previous = repository.worker(id).map(WorkerRegistration::generation).orElse(0L);
            var next = new WorkerRegistration(id, kinds, types, clock.instant().plus(lifetime), previous + 1);
            if (repository.saveWorker(next, previous)) return next;
        }
        throw new ConcurrentModificationException("Worker registration is busy");
    }
    @Override public WorkerRegistration heartbeatWorker(String id, long generation, Duration lifetime) {
        positive(lifetime);
        var old = activeWorker(id, generation);
        var next = new WorkerRegistration(id, old.kinds(), old.types(), clock.instant().plus(lifetime), generation);
        if (!repository.saveWorker(next, generation)) throw new LeaseRejectedException("Worker generation is stale");
        return next;
    }
    public WorkerRegistration activeWorker(String id, long generation) {
        var worker = repository.worker(id).orElseThrow(() -> new LeaseRejectedException("Worker is not registered"));
        if (worker.generation() != generation || !clock.instant().isBefore(worker.expiresAt())) throw new LeaseRejectedException("Worker registration is expired or stale");
        return worker;
    }
    @Override public Optional<TaskAssignment> claimRegistered(UUID workflow, String id, long generation, Duration lease) {
        positive(lease);
        var worker = activeWorker(id, generation);
        var remaining = Duration.between(clock.instant(), worker.expiresAt());
        return workflows.claim(workflow, new Actor("worker", id), worker.kinds(), worker.types(), lease.compareTo(remaining) > 0 ? remaining : lease);
    }
    @Override public WorkflowSchedule schedule(String name, String cron, String zone, Instant at, Actor actor) {
        repository.definition(name).orElseThrow(() -> new NoSuchElementException("Unknown workflow definition"));
        var zoneId = ZoneId.of(zone);
        if (cron != null) calculator.next(cron, zoneId, clock.instant()); // validate even when an explicit first firing is provided
        var nextAt = at != null ? at : cron != null ? calculator.next(cron, zoneId, clock.instant()) : null;
        var schedule = new WorkflowSchedule(UUID.randomUUID(), name, cron, zone, nextAt, true, actor, 0);
        if (!repository.saveSchedule(schedule, -1)) throw new IllegalStateException("Schedule id collision");
        return schedule;
    }
    @Override public WorkflowSchedule disableSchedule(UUID id, long version) {
        var old = repository.schedule(id).orElseThrow(() -> new NoSuchElementException("Unknown schedule"));
        if (old.version() != version) throw new ConcurrentModificationException("Schedule changed");
        var next = new WorkflowSchedule(id, old.definitionName(), old.cron(), old.zone(), old.nextAt(), false, old.actor(), version + 1);
        if (!repository.saveSchedule(next, version)) throw new ConcurrentModificationException("Schedule changed");
        return next;
    }

    @Override public synchronized void tickBatch() {
        for (var schedule : repository.dueSchedules(clock.instant(), 100)) {
            try {
                var definition = repository.definition(schedule.definitionName()).orElseThrow();
                var instanceId = UUID.nameUUIDFromBytes((schedule.id() + "/" + schedule.version()).getBytes(java.nio.charset.StandardCharsets.UTF_8));
                var instance = Workflow.create(instanceId, definition, clock.instant(), schedule.actor());
                var events = new ArrayList<>(instance.auditTrail());
                events.add(new AuditEvent(2, clock.instant(), schedule.actor(), "SCHEDULE_FIRED", null, definition.revision(),
                        Map.of("scheduleId", schedule.id().toString(), "scheduledAt", schedule.nextAt().toString())));
                instance = new Workflow(instance.id(), definition, instance.status(), instance.tasks(), instance.createdAt(), 0,
                        events, instance.cursor(), instance.graphRuntime(), instance.compensationLog());
                var nextAt = schedule.cron() == null ? schedule.nextAt() : calculator.next(schedule.cron(), ZoneId.of(schedule.zone()), schedule.nextAt());
                var next = new WorkflowSchedule(schedule.id(), schedule.definitionName(), schedule.cron(), schedule.zone(), nextAt,
                        schedule.cron() != null, schedule.actor(), schedule.version() + 1);
                if (repository.fireSchedule(schedule, next, instance)) observer.transitioned(null, instance, "SUBMITTED");
            } catch (RuntimeException failure) { log("Schedule firing failed: " + schedule.id(), failure); }
        }
        var active = repository.scanActive(scanCursor, 100);
        if (active.isEmpty()) { scanCursor = null; return; }
        for (var workflow : active) {
            try { workflows.tick(workflow.id()); }
            catch (RuntimeException failure) { log("Workflow recovery failed: " + workflow.id(), failure); }
        }
        scanCursor = active.getLast().id();
    }
    private static void positive(Duration duration) {
        if (duration == null || duration.isNegative() || duration.isZero()) throw new IllegalArgumentException("Positive duration required");
    }
    private static void log(String message, RuntimeException failure) { System.getLogger(RuntimeService.class.getName()).log(System.Logger.Level.WARNING, message, failure); }
}
