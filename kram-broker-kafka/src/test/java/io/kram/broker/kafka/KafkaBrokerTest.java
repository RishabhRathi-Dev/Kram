package io.kram.broker.kafka;

import io.kram.broker.*;
import org.apache.kafka.clients.producer.MockProducer;
import org.apache.kafka.clients.consumer.*;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.junit.jupiter.api.Test;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

class KafkaBrokerTest {
    @Test void publicationPreservesEnvelopeAndAcknowledgesOnlySuccessfulDelivery() throws Exception {
        var producer = new MockProducer<byte[], byte[]>(true, null, new ByteArraySerializer(), new ByteArraySerializer());
        var consumer = new MockConsumer<byte[], byte[]>(OffsetResetStrategy.EARLIEST);
        var broker = new KafkaBroker(producer, () -> consumer);
        var message = new Message(UUID.randomUUID(), "work", "key", new byte[]{1, 2, 3}, Map.of("type", "wakeup"));
        broker.publish(message);
        assertEquals(message.id(), MessageCodec.decode(producer.history().getFirst().value()).id());
        var partition = new TopicPartition("work", 0); var delivered = new CountDownLatch(1); var attempts = new AtomicInteger();
        consumer.schedulePollTask(() -> {
            consumer.rebalance(List.of(partition)); consumer.updateBeginningOffsets(Map.of(partition, 0L));
            consumer.addRecord(new ConsumerRecord<>("work", 0, 0, new byte[0], MessageCodec.encode(message)));
        });
        consumer.schedulePollTask(() -> consumer.addRecord(new ConsumerRecord<>("work", 0, 0, new byte[0], MessageCodec.encode(message))));
        try (broker; var subscription = broker.subscribe("work", "group", delivery -> {
            if (attempts.incrementAndGet() == 1) delivery.nack(); else { delivery.ack(); delivered.countDown(); }
        })) {
            assertTrue(delivered.await(5, TimeUnit.SECONDS));
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (consumer.committed(Set.of(partition)).get(partition) == null && System.nanoTime() < deadline) Thread.sleep(10);
            assertEquals(1, consumer.committed(Set.of(partition)).get(partition).offset());
            assertEquals(2, attempts.get());
        }
    }
}
