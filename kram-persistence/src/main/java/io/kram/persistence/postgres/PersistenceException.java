package io.kram.persistence.postgres;

public final class PersistenceException extends RuntimeException {
    public PersistenceException(String message, Throwable cause) { super(message, cause); }
}
