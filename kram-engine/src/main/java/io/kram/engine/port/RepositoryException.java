package io.kram.engine.port;

/** Infrastructure failure exposed through repository and application contracts. */
public class RepositoryException extends RuntimeException {
    public RepositoryException(String message, Throwable cause) { super(message, cause); }
}
