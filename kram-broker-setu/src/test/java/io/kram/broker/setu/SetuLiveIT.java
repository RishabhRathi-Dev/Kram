package io.kram.broker.setu;

import io.kram.broker.Message;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

/** Opt-in against the actual external Setu broker; its Java-26 server stays outside Kram. */
@EnabledIfEnvironmentVariable(named = "KRAM_TEST_SETU_HOST", matches = ".+")
class SetuLiveIT {
    @Test void externalSetuProducesFetchesRetriesAndAcknowledges() throws Exception {
        var topic = "kram-test-" + UUID.randomUUID(); var received = new CountDownLatch(1); var attempts = new AtomicInteger();
        try (var broker = new SetuBroker(System.getenv("KRAM_TEST_SETU_HOST"), Integer.parseInt(System.getenv().getOrDefault("KRAM_TEST_SETU_PORT", "9092")), null, "test-member")) {
            var id = UUID.randomUUID();
            try (var subscription = broker.subscribe(topic, "test-group", delivery -> {
                assertEquals(id, delivery.message().id());
                if (attempts.incrementAndGet() == 1) delivery.nack(); else { delivery.ack(); received.countDown(); }
            })) {
                // Memory-mode subscribers join at the current end. Repeat a wakeup until joined.
                for (int i = 0; i < 15 && received.getCount() > 0; i++) {
                    broker.publish(new Message(id, topic, "key", new byte[]{42}, Map.of("type", "test")));
                    received.await(1, TimeUnit.SECONDS);
                }
                assertEquals(0, received.getCount()); assertTrue(attempts.get() >= 2);
            }
        }
    }
}
