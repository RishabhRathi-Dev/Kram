package io.kram.server;

import io.kram.engine.domain.DispatchEvent;
import io.kram.persistence.json.JsonCodec;
import io.kram.server.configuration.Environment;
import io.kram.worker.execution.LocalWorker;
import io.kram.worker.handler.*;
import io.kram.worker.http.HttpTaskClient;
import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;

/** Separate network worker process with bounded concurrency, automatic heartbeats and recovery polling. */
public final class KramWorkerMain {
    private KramWorkerMain() { }
    public static void main(String[] args) throws Exception {
        String id = Environment.required("KRAM_WORKER_ID");
        var http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5));
        var tls = Environment.tls("KRAM_TLS", false); if (tls != null) http.sslContext(tls);
        var client = new HttpTaskClient(URI.create(Environment.required("KRAM_SERVER_URL")), id, () -> Environment.secret("KRAM_WORKER_TOKEN"), http.build());
        var handlers = new HashMap<String, TaskHandler>(); handlers.put("echo", context -> context.assignment().task().input());
        handlers.put("fail", context -> { throw new IllegalStateException(context.assignment().task().input().getOrDefault("message", "Requested demonstration failure")); });
        for (var provider : ServiceLoader.load(TaskHandlerProvider.class)) provider.handlers().forEach((type, handler) -> {
            if (handlers.putIfAbsent(type, handler) != null) throw new IllegalArgumentException("Duplicate handler type: " + type);
        });
        var lifetime = Duration.ofSeconds(60); client.register(handlers.keySet(), lifetime);
        var worker = new LocalWorker(client, id, Duration.ofSeconds(30), handlers, true);
        int concurrency = Environment.integer("KRAM_WORKER_CONCURRENCY", 4);
        if (concurrency < 1 || concurrency > 1024) throw new IllegalArgumentException("Worker concurrency must be 1..1024");
        var pool = new ThreadPoolExecutor(concurrency, concurrency, 0, TimeUnit.SECONDS, new ArrayBlockingQueue<>(concurrency * 8), Thread.ofVirtual().factory());
        var membership = Executors.newSingleThreadScheduledExecutor(Thread.ofVirtual().factory());
        var membershipFailure = new AtomicReference<RuntimeException>();
        membership.scheduleWithFixedDelay(() -> { try { client.heartbeatWorker(lifetime); } catch (RuntimeException failure) { membershipFailure.compareAndSet(null, failure); } }, 10, 10, TimeUnit.SECONDS);
        java.util.function.Consumer<UUID> wake = workflow -> {
            try { pool.execute(() -> { try { worker.runOnce(workflow); } catch (RuntimeException failure) { System.getLogger(KramWorkerMain.class.getName()).log(System.Logger.Level.WARNING, "Task pass failed; durable recovery will retry", failure); } }); }
            catch (RejectedExecutionException full) { /* durable fallback polling supplies backpressure */ }
        };
        var broker = Environment.broker(id); var json = new JsonCodec();
        var subscription = broker.subscriber() == null ? null : broker.subscriber().subscribe(Environment.value("KRAM_TOPIC", "kram-workflows"), "kram-workers", delivery -> {
            var event = json.read(new String(delivery.message().payload(), java.nio.charset.StandardCharsets.UTF_8), DispatchEvent.class);
            wake.accept(event.workflowId()); delivery.ack();
        });
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            if (subscription != null) subscription.close(); broker.close(); membership.shutdownNow(); pool.shutdown();
            try { if (!pool.awaitTermination(30, TimeUnit.SECONDS)) pool.shutdownNow(); } catch (InterruptedException interrupted) { pool.shutdownNow(); Thread.currentThread().interrupt(); }
            worker.close();
        }, "kram-worker-shutdown"));
        UUID cursor = null;
        while (!Thread.currentThread().isInterrupted()) {
            if (membershipFailure.get() != null) throw membershipFailure.get();
            try {
                var page = client.active(cursor);
                for (var workflow : page) for (int i = 0; i < concurrency; i++) wake.accept(workflow);
                cursor = page.isEmpty() ? null : page.getLast();
            } catch (RuntimeException failure) { System.getLogger(KramWorkerMain.class.getName()).log(System.Logger.Level.WARNING, "Worker scan will retry", failure); }
            Thread.sleep(1000);
        }
    }
}
