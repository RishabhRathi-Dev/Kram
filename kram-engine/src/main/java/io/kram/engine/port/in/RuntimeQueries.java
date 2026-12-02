package io.kram.engine.port.in;

import io.kram.engine.domain.Workflow;
import io.kram.engine.domain.WorkflowSchedule;
import io.kram.engine.domain.WorkerRegistration;
import java.util.List;
import java.util.UUID;

/** Read use cases shared by inbound adapters; storage remains behind output ports. */
public interface RuntimeQueries {
    List<Workflow> activeWorkflows(UUID after, int limit);
    List<WorkerRegistration> workers();
    WorkflowSchedule getSchedule(UUID id);
    boolean healthy();
}
