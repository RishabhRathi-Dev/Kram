package io.kram.broker.kafka;

import io.kram.broker.*;
import org.apache.kafka.clients.producer.*;
import org.apache.kafka.clients.consumer.*;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.errors.WakeupException;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

/** Kafka types and delivery-offset policy remain entirely outside the engine. */
public final class KafkaBroker implements MessagePublisher, MessageSubscriber, AutoCloseable {
    private final Producer<byte[], byte[]> producer;
    private final java.util.function.Function<String, org.apache.kafka.clients.consumer.Consumer<byte[], byte[]>> consumers;
    private final Set<ConsumerHandle> subscriptions = ConcurrentHashMap.newKeySet();

    public KafkaBroker(Properties config) {
        var producerConfig = new Properties(); producerConfig.putAll(config);
        producerConfig.put("acks", "all"); producerConfig.put("enable.idempotence", "true");
        producer = new KafkaProducer<>(producerConfig, new ByteArraySerializer(), new ByteArraySerializer());
        consumers = group -> {
            var consumerConfig = new Properties(); consumerConfig.putAll(config);
            consumerConfig.put("group.id", group); consumerConfig.put("enable.auto.commit", "false"); consumerConfig.put("auto.offset.reset", "earliest");
            return new KafkaConsumer<>(consumerConfig, new ByteArrayDeserializer(), new ByteArrayDeserializer());
        };
    }
    public KafkaBroker(Producer<byte[], byte[]> producer, Supplier<org.apache.kafka.clients.consumer.Consumer<byte[], byte[]>> consumers) {
        this.producer = producer; this.consumers = group -> consumers.get();
    }
    @Override public void publish(Message message) {
        try { producer.send(new ProducerRecord<>(message.topic(), message.key().getBytes(StandardCharsets.UTF_8), MessageCodec.encode(message))).get(30, TimeUnit.SECONDS); }
        catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); throw new IllegalStateException("Kafka publication interrupted", interrupted); }
        catch (ExecutionException | TimeoutException failure) { throw new IllegalStateException("Kafka publication failed", failure); }
    }
    @Override public ConsumerHandle subscribe(String topic, String group, java.util.function.Consumer<Delivery> handler) {
        var consumer = consumers.apply(group); var running = new AtomicBoolean(true);
        var thread = Thread.ofVirtual().unstarted(() -> {
            try {
                consumer.subscribe(List.of(topic));
                while (running.get()) {
                    try {
                    var retried = new HashSet<TopicPartition>();
                    for (var record : consumer.poll(Duration.ofMillis(250))) {
                        var partition = new TopicPartition(record.topic(), record.partition());
                        if (retried.contains(partition)) continue;
                        var acknowledged = new AtomicBoolean();
                        try {
                            var message = MessageCodec.decode(record.value());
                            if (!topic.equals(message.topic())) throw new IllegalArgumentException("Envelope topic mismatch");
                            handler.accept(new Delivery() {
                                @Override public Message message() { return message; }
                                @Override public void ack() { acknowledged.set(true); }
                                @Override public void nack() { acknowledged.set(false); }
                            });
                        } catch (RuntimeException failure) { System.getLogger(getClass().getName()).log(System.Logger.Level.WARNING, "Kafka delivery failed", failure); }
                        if (acknowledged.get()) consumer.commitSync(Map.of(partition, new OffsetAndMetadata(record.offset() + 1)));
                        else { consumer.seek(partition, record.offset()); retried.add(partition); }
                    }
                    } catch (WakeupException stopped) { throw stopped; }
                    catch (RuntimeException failure) {
                        System.getLogger(getClass().getName()).log(System.Logger.Level.WARNING, "Kafka consumer will rejoin from committed offsets", failure);
                        consumer.unsubscribe(); consumer.subscribe(List.of(topic));
                        try { Thread.sleep(250); } catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); break; }
                    }
                }
            } catch (WakeupException stopped) { if (running.get()) throw stopped; }
            finally { consumer.close(Duration.ofSeconds(5)); }
        });
        ConsumerHandle handle = () -> {
            running.set(false); consumer.wakeup();
            try { thread.join(Duration.ofSeconds(6)); } catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
        };
        subscriptions.add(handle); thread.start(); return handle;
    }
    @Override public void close() { subscriptions.forEach(ConsumerHandle::close); producer.close(Duration.ofSeconds(5)); }
}
