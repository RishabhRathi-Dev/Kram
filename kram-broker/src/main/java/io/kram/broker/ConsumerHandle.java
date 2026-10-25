package io.kram.broker;

@FunctionalInterface
public interface ConsumerHandle extends AutoCloseable {
    @Override
    void close();
}
