package io.kram.server.metrics;

import io.kram.engine.domain.*;
import io.kram.engine.port.out.*;
import java.time.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.DoubleAdder;
import java.util.concurrent.atomic.LongAdder;

/** Bounded-cardinality Prometheus counters; persistence-backed gauges survive restart. */
public final class PrometheusMetrics implements WorkflowObserver {
    private final ConcurrentHashMap<String, LongAdder> counters = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, DoubleAdder> seconds = new ConcurrentHashMap<>();
    private final RuntimeRepository repository;
    public PrometheusMetrics(RuntimeRepository repository) { this.repository = repository; }
    private void count(String name) { counters.computeIfAbsent(name, key -> new LongAdder()).increment(); }
    private void duration(String name, Instant from, Instant to) {
        seconds.computeIfAbsent(name + "_sum", key -> new DoubleAdder()).add(Math.max(0, Duration.between(from, to).toNanos() / 1_000_000_000.0)); count(name + "_count");
    }
    @Override public void transitioned(Workflow before, Workflow after, String action) {
        count("kram_commands_total{action=\"" + action + "\"}");
        var at = after.auditTrail().getLast().at();
        if (before == null) count("kram_workflows_submitted_total");
        if (after.terminal() && (before == null || !before.terminal())) {
            count("kram_workflows_finished_total{status=\"" + after.status() + "\"}"); duration("kram_workflow_duration_seconds", after.createdAt(), at);
        }
        if (before != null) for (var event : after.auditTrail().subList(before.auditTrail().size(), after.auditTrail().size())) {
            if (event.action().equals("COMPLETED")) {
                var old = before.tasks().get(event.taskId());
                if (old != null && old.startedAt() != null) duration("kram_task_duration_seconds", old.startedAt(), at);
                count("kram_tasks_completed_total");
            }
        }
        if (before != null) for (var entry : after.tasks().entrySet()) {
            var old = before.tasks().get(entry.getKey()); var task = entry.getValue();
            if (old == null || old.equals(task)) continue;
            if (task.status() == TaskStatus.RETRYING) count("kram_task_retries_total");
            if (task.status() == TaskStatus.DEAD_LETTER) count("kram_task_dead_letters_total");
            if (old.expired(at)) count("kram_lease_expirations_total");
            if (task.status() == TaskStatus.RUNNING && old.status() == TaskStatus.LEASED) duration("kram_task_start_delay_seconds", old.availableAt(), at);
        }
    }
    public String render(Clock clock) {
        var output = new StringBuilder(); counters.forEach((name, value) -> output.append(name).append(' ').append(value.sum()).append('\n'));
        seconds.forEach((name, value) -> output.append(name).append(' ').append(value.sum()).append('\n'));
        long workflows = 0, active = 0, queued = 0; java.util.UUID cursor = null;
        while (true) {
            var page = repository.scanActive(cursor, 1000); if (page.isEmpty()) break;
            workflows += page.size();
            for (var workflow : page) for (var task : workflow.tasks().values()) {
                if (task.active()) active++; if (task.status() == TaskStatus.SCHEDULED) queued++;
            }
            cursor = page.getLast().id();
        }
        var outbox = repository.outboxStats();
        output.append("kram_outbox_pending ").append(outbox.pending()).append('\n').append("kram_outbox_oldest_age_seconds ")
                .append(outbox.oldest() == null ? 0 : Math.max(0, Duration.between(outbox.oldest(), clock.instant()).toSeconds())).append('\n');
        return output.append("kram_active_workflows ").append(workflows).append('\n').append("kram_active_tasks ").append(active).append('\n')
                .append("kram_queue_depth ").append(queued).append('\n').append("kram_active_workers ").append(repository.workers(clock.instant()).size()).append('\n').toString();
    }

    public void published(long nanos, boolean success) {
        count(success ? "kram_broker_publications_total" : "kram_broker_publication_failures_total");
        seconds.computeIfAbsent("kram_broker_publish_duration_seconds_sum", key -> new DoubleAdder()).add(nanos / 1_000_000_000.0);
        count("kram_broker_publish_duration_seconds_count");
    }
}
