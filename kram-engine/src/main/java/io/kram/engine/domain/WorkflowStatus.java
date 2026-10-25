package io.kram.engine.domain;

public enum WorkflowStatus {
    CREATED, RUNNING, COMPLETED, FAILED, CANCELLED, COMPENSATING, COMPENSATED, COMPENSATION_FAILED
}
