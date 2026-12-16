package io.kram.engine.domain;

import java.util.ConcurrentModificationException;

/** A caller reused a submission key with a different workflow definition. */
public final class SubmissionConflictException extends ConcurrentModificationException {
    public SubmissionConflictException() {
        super("Idempotency-Key already used for a different definition. Retry with the original definition.");
    }
}
