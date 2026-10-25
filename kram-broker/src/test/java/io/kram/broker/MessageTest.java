package io.kram.broker;

import org.junit.jupiter.api.Test;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;

class MessageTest {
    @Test
    void transportEnvelopeDefensivelyCopiesPayloadAndHeaders() {
        byte[] payload = {1, 2, 3};
        var headers = new HashMap<>(Map.of("content-type", "application/json"));
        var message = new Message(UUID.randomUUID(), "tasks", "key", payload, headers);
        payload[0] = 9;
        headers.clear();
        assertArrayEquals(new byte[]{1, 2, 3}, message.payload());
        byte[] retrieved = message.payload();
        retrieved[1] = 9;
        assertArrayEquals(new byte[]{1, 2, 3}, message.payload());
        assertEquals("application/json", message.headers().get("content-type"));
        assertThrows(UnsupportedOperationException.class, () -> message.headers().clear());
    }

    @Test
    void topicMustBePresent() {
        assertThrows(IllegalArgumentException.class,
                () -> new Message(UUID.randomUUID(), " ", "key", new byte[0], Map.of()));
    }
}
