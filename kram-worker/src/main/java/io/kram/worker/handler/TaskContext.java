package io.kram.worker.handler;

import io.kram.engine.port.in.TaskAssignment;
import java.util.Objects;

public record TaskContext(TaskAssignment assignment, Runnable heartbeat) {
    public TaskContext {
        Objects.requireNonNull(assignment);
        Objects.requireNonNull(heartbeat);
    }
}
