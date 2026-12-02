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
        var topic = "kram-test-" + UUID.randomUUID();
        var joined = new CountDownLatch(1);
        var received = new CompletableFuture<Message>();
        var progressed = new CountDownLatch(1);
        var deliveries = new ConcurrentLinkedQueue<Message>();
        var attempts = new AtomicInteger();
        try (var broker = new SetuBroker(System.getenv("KRAM_TEST_SETU_HOST"), Integer.parseInt(System.getenv().getOrDefault("KRAM_TEST_SETU_PORT", "9092")), null, "test-member")) {
            var probeId = UUID.randomUUID();
            var barrierId = UUID.randomUUID();
            var expected = new Message(UUID.randomUUID(), topic, "key", new byte[]{42}, Map.of("type", "test"));
            try (var subscription = broker.subscribe(topic, "test-group", delivery -> {
                if (delivery.message().id().equals(probeId)) {
                    delivery.ack(); joined.countDown(); return;
                }
                if (delivery.message().id().equals(barrierId)) {
                    delivery.ack(); progressed.countDown(); return;
                }
                deliveries.add(delivery.message());
                if (attempts.incrementAndGet() == 1) delivery.nack();
                else { delivery.ack(); received.complete(delivery.message()); }
            })) {
                // Memory members start at the current end. Probes establish membership first.
                for (int i = 0; i < 15 && joined.getCount() > 0; i++) {
                    broker.publish(new Message(probeId, topic, "probe", new byte[0], Map.of()));
                    joined.await(1, TimeUnit.SECONDS);
                }
                assertEquals(0, joined.getCount(), "Setu subscription did not become ready");
                // Publish exactly once: a second delivery must come from nack redelivery.
                broker.publish(expected);
                var actual = received.get(15, TimeUnit.SECONDS);
                assertEquals(expected.id(), actual.id());
                assertEquals(expected.topic(), actual.topic());
                assertEquals(expected.key(), actual.key());
                assertEquals(expected.headers(), actual.headers());
                assertArrayEquals(expected.payload(), actual.payload());
                // Reaching a later record proves the target's acknowledgement was committed.
                broker.publish(new Message(barrierId, topic, "barrier", new byte[0], Map.of()));
                assertTrue(progressed.await(15, TimeUnit.SECONDS), "Acknowledgement did not advance the subscription");
                assertEquals(2, attempts.get());
                for (var delivery : deliveries) {
                    assertEquals(expected.id(), delivery.id());
                    assertArrayEquals(expected.payload(), delivery.payload());
                }
            }
        }
    }
}
