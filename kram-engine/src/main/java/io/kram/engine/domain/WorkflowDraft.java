package io.kram.engine.domain;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/** Mutable authoring state, independent of immutable published workflow revisions.
 * JSON strings are opaque to the engine and may describe an incomplete definition. */
public record WorkflowDraft(UUID id, String name, String definitionJson, String editorJson,
                            long version, Actor actor, Instant updatedAt) {
    public WorkflowDraft {
        Objects.requireNonNull(id);
        Objects.requireNonNull(definitionJson);
        Objects.requireNonNull(editorJson);
        Objects.requireNonNull(actor);
        Objects.requireNonNull(updatedAt);
        if (name == null || name.isBlank()) throw new IllegalArgumentException("Draft name is required");
        if (version < 0) throw new IllegalArgumentException("Draft version must be nonnegative");
    }
}
