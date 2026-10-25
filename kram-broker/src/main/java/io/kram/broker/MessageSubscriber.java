package io.kram.broker;

import java.util.function.Consumer;

public interface MessageSubscriber {
    ConsumerHandle subscribe(String topic, String consumerGroup, Consumer<Delivery> handler);

    interface Delivery {
        Message message();
        void ack();
        void nack();
    }
}
