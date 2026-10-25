package io.kram.engine.port.out;

import io.kram.engine.domain.Workflow;

@FunctionalInterface
public interface WorkflowObserver {
    WorkflowObserver NONE = (before, after, action) -> { };
    void transitioned(Workflow before, Workflow after, String action);
}
