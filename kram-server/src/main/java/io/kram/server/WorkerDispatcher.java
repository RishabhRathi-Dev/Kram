package io.kram.server;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Consumer;

/** Shares a bounded worker pool between durable polling and broker wakeups. */
final class WorkerDispatcher {
    private final Executor pool;
    private final int concurrency;
    private final Consumer<UUID> runOnce;

    WorkerDispatcher(Executor pool, int concurrency, Consumer<UUID> runOnce) {
        this.pool = pool;
        this.concurrency = concurrency;
        this.runOnce = runOnce;
    }

    boolean offer(UUID workflow) {
        try {
            pool.execute(() -> runOnce.accept(workflow));
            return true;
        } catch (RejectedExecutionException full) {
            return false;
        }
    }

    UUID dispatchPage(UUID cursor, List<UUID> page) {
        if (page.isEmpty()) return null;
        // Give each workflow one chance before requesting parallel claims on the same run.
        // Only the first pass advances the cursor, so saturation never skips an unqueued ID.
        for (int pass = 0; pass < concurrency; pass++) {
            for (var workflow : page) {
                if (!offer(workflow)) return cursor;
                if (pass == 0) cursor = workflow;
            }
        }
        return cursor;
    }
}
