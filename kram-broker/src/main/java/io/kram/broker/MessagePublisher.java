package io.kram.broker;

@FunctionalInterface
public interface MessagePublisher {
    /** Return only after the transport accepts the message; failures must be surfaced. */
    void publish(Message message);
}
