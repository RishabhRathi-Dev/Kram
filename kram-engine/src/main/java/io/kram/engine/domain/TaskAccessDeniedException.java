package io.kram.engine.domain;

/** The authenticated actor does not own this task attempt. */
public final class TaskAccessDeniedException extends RuntimeException {
    public TaskAccessDeniedException() { super("Task access denied"); }
}
