package io.kram.engine.domain;

import java.time.Instant;

public record DefinitionRevision(WorkflowDefinition definition, MigrationPlan migration, Actor actor, Instant at) { }
