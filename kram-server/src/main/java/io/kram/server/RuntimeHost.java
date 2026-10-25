package io.kram.server;

import io.kram.engine.port.in.RuntimeOperations;
import io.kram.server.messaging.OutboxDispatcher;
import java.util.concurrent.*;

/** Thread/lifecycle adapter. Failed passes are logged and retried on the next interval. */
public final class RuntimeHost implements AutoCloseable {
    private final ScheduledExecutorService timers = Executors.newScheduledThreadPool(2, Thread.ofVirtual().factory());
    public RuntimeHost(RuntimeOperations runtime, OutboxDispatcher outbox) {
        timers.scheduleWithFixedDelay(() -> safe(runtime::tickBatch), 0, 250, TimeUnit.MILLISECONDS);
        if (outbox != null) timers.scheduleWithFixedDelay(() -> safe(outbox::runOnce), 0, 250, TimeUnit.MILLISECONDS);
    }
    private static void safe(Runnable operation) {
        try { operation.run(); } catch (RuntimeException failure) { System.getLogger(RuntimeHost.class.getName()).log(System.Logger.Level.WARNING, "Runtime pass will retry", failure); }
    }
    @Override public void close() { timers.shutdownNow(); }
}
