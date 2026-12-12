package io.kram.engine.port.in;

import io.kram.engine.domain.*;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

public interface RuntimeOperations extends RuntimeQueries, AuthenticatedTaskOperations {
    WorkerRegistration register(String workerId, Set<String> kinds, Set<String> types, Duration lifetime);
    WorkerRegistration heartbeatWorker(String workerId, long generation, Duration lifetime);
    Optional<TaskAssignment> claimRegistered(UUID workflowId, String workerId, long generation, Duration lease);
    WorkflowSchedule schedule(String definitionName, String cron, String zone, Instant at, Actor actor);
    WorkflowSchedule disableSchedule(UUID id, long version);
    WorkflowSchedule updateSchedule(UUID id, long expectedVersion, String cron, String zone, Instant at, boolean enabled, Actor actor);
    void tickBatch();
}
