package io.kram.security;

public final class AccessDeniedException extends RuntimeException {
    public AccessDeniedException() { super("Required scope is missing"); }
}
