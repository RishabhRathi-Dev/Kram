package io.kram.engine.port.out;

import io.kram.engine.domain.*;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Runtime persistence capabilities, implemented by database and development adapters. */
public interface RuntimeRepository extends WorkflowRepository {
    List<Workflow> scanActive(UUID after, int limit);
    List<Workflow> scanWorkflows(UUID after, int limit, String definitionName, WorkflowStatus status);
    List<WorkflowSchedule> schedules(UUID after, int limit);
    List<OutboxDelivery> leaseOutbox(int limit, Duration duration, Instant now);
    OutboxStats outboxStats();
    boolean acknowledgeOutbox(UUID id, UUID token, Instant now);
    boolean retryOutbox(UUID id, UUID token, Instant nextAt, String error, Instant now);
    boolean saveWorker(WorkerRegistration worker, long expectedGeneration);
    Optional<WorkerRegistration> worker(String id);
    List<WorkerRegistration> workers(Instant now);
    boolean saveSchedule(WorkflowSchedule schedule, long expectedVersion);
    Optional<WorkflowSchedule> schedule(UUID id);
    List<WorkflowSchedule> dueSchedules(Instant now, int limit);
    /** Atomically insert the scheduled instance and advance/disable the schedule. */
    boolean fireSchedule(WorkflowSchedule expected, WorkflowSchedule next, Workflow instance);
    boolean healthy();
}
