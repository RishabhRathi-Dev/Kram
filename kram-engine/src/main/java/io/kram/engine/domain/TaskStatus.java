package io.kram.engine.domain;

public enum TaskStatus {
    PENDING, SCHEDULED, LEASED, RUNNING, SUCCESS, RETRYING, DEAD_LETTER, CANCELLED, SKIPPED
}
