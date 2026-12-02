package io.kram.persistence.postgres;

import io.kram.engine.port.RepositoryException;

public final class PersistenceException extends RepositoryException {
    public PersistenceException(String message, Throwable cause) { super(message, cause); }
}
