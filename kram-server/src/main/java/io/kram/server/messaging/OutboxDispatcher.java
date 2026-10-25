package io.kram.server.messaging;

import io.kram.broker.Message;
import io.kram.broker.MessagePublisher;
import io.kram.engine.port.out.RuntimeRepository;
import io.kram.persistence.json.JsonCodec;
import java.time.*;
import java.util.Map;

/** Broker acceptance and database acknowledgment are separate: duplicate wakeups are expected. */
public final class OutboxDispatcher {
    private final RuntimeRepository repository; private final MessagePublisher publisher; private final Clock clock;
    private final String topic; private final JsonCodec json = new JsonCodec();
    private final io.kram.server.metrics.PrometheusMetrics metrics;
    public OutboxDispatcher(RuntimeRepository repository, MessagePublisher publisher, String topic, Clock clock) {
        this(repository, publisher, topic, clock, null);
    }
    public OutboxDispatcher(RuntimeRepository repository, MessagePublisher publisher, String topic, Clock clock, io.kram.server.metrics.PrometheusMetrics metrics) {
        this.repository = repository; this.publisher = publisher; this.topic = topic; this.clock = clock;
        this.metrics = metrics;
    }
    public void runOnce() {
        // Lease one at a time so a slow broker cannot exhaust later items' lease windows.
        for (int item = 0; item < 25; item++) {
            var pending = repository.leaseOutbox(1, Duration.ofMinutes(2), clock.instant());
            if (pending.isEmpty()) return;
            var delivery = pending.getFirst(); long started = System.nanoTime();
            try {
                var event = delivery.event();
                publisher.publish(new Message(event.id(), topic, event.workflowId().toString(), json.write(event).getBytes(java.nio.charset.StandardCharsets.UTF_8), Map.of("type", "workflow.changed")));
                repository.acknowledgeOutbox(event.id(), delivery.token(), clock.instant());
                if (metrics != null) metrics.published(System.nanoTime() - started, true);
            } catch (RuntimeException failure) {
                if (metrics != null) metrics.published(System.nanoTime() - started, false);
                long delay = Math.min(60, 1L << Math.min(6, delivery.attempts()));
                repository.retryOutbox(delivery.event().id(), delivery.token(), clock.instant().plusSeconds(delay), failure.getClass().getSimpleName(), clock.instant());
                System.getLogger(getClass().getName()).log(System.Logger.Level.WARNING, "Outbox publication will retry", failure);
            }
        }
    }
}
