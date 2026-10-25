package io.kram.engine.domain;

/** Identity is supplied by a trusted inbound adapter, not by task payloads. */
public record Actor(String kind, String id) {
    public static final Actor SYSTEM = new Actor("system", "kram");
    public Actor {
        if (kind == null || kind.isBlank() || id == null || id.isBlank()) {
            throw new IllegalArgumentException("Actor kind and id are required");
        }
    }
}
