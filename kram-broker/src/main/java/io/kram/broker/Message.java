package io.kram.broker;

import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/** Broker-neutral transport envelope. Payload serialization belongs in adapters. */
public record Message(UUID id, String topic, String key, byte[] payload, Map<String, String> headers) {
    public Message {
        Objects.requireNonNull(id);
        if (topic == null || topic.isBlank()) throw new IllegalArgumentException("Topic is required");
        Objects.requireNonNull(key);
        payload = payload.clone();
        headers = Map.copyOf(headers);
    }

    @Override
    public byte[] payload() {
        return payload.clone();
    }
}
