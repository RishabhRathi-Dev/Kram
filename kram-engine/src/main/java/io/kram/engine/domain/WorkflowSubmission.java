package io.kram.engine.domain;

/** The current run and whether this request created it. */
public record WorkflowSubmission(Workflow workflow, boolean created) {
    /** Compare with the immutable submission revision, even if the run has since migrated. */
    public static WorkflowSubmission existing(Workflow current, WorkflowDefinition original, WorkflowDefinition requested) {
        if (!original.equals(requested)) throw new SubmissionConflictException();
        return new WorkflowSubmission(current, false);
    }
}
