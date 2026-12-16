package io.kram.server;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class WorkerDispatcherTest {
    @Test void saturatedPollsReachEveryWorkflowBeforeWrapping() {
        var page = IntStream.rangeClosed(1, 100).mapToObj(i -> new UUID(0, i)).toList();
        var pool = new PausedPool(36);
        var visited = new ArrayList<UUID>();
        var dispatcher = new WorkerDispatcher(pool, 4, visited::add);

        var cursor = dispatcher.dispatchPage(null, page);
        assertEquals(page.get(35), cursor);
        var remaining = page.subList(36, page.size());
        assertEquals(cursor, dispatcher.dispatchPage(cursor, remaining), "No capacity must preserve the cursor");
        pool.drain();
        cursor = dispatcher.dispatchPage(cursor, remaining);
        assertEquals(page.get(71), cursor);
        pool.drain();
        cursor = dispatcher.dispatchPage(cursor, page.subList(72, page.size()));
        assertEquals(page.getLast(), cursor, "Rejected extra claims must not rewind the cursor");
        pool.drain();
        assertEquals(page, visited.subList(0, page.size()));
        assertNull(dispatcher.dispatchPage(cursor, List.of()));
    }

    @Test void spareCapacityAllowsParallelClaimsForOneWorkflow() {
        var workflow = new UUID(0, 1);
        var pool = new PausedPool(8);
        var visited = new ArrayList<UUID>();
        var dispatcher = new WorkerDispatcher(pool, 4, visited::add);
        assertEquals(workflow, dispatcher.dispatchPage(null, List.of(workflow)));
        pool.drain();
        assertEquals(List.of(workflow, workflow, workflow, workflow), visited);
    }

    @Test void brokerWakeupsLeaveThePollingCursorAtTheLastAcceptedWorkflow() {
        var first = new UUID(0, 1);
        var second = new UUID(0, 2);
        var pool = new PausedPool(1);
        var visited = new ArrayList<UUID>();
        var dispatcher = new WorkerDispatcher(pool, 1, visited::add);
        assertTrue(dispatcher.offer(first));
        assertFalse(dispatcher.offer(second));
        assertNull(dispatcher.dispatchPage(null, List.of(second)));
        pool.drain();
        assertEquals(second, dispatcher.dispatchPage(null, List.of(second)));
        pool.drain();
        assertEquals(List.of(first, second), visited);
    }

    private static final class PausedPool implements Executor {
        private final ArrayBlockingQueue<Runnable> queued;
        PausedPool(int capacity) { queued = new ArrayBlockingQueue<>(capacity); }
        @Override public void execute(Runnable task) {
            if (!queued.offer(task)) throw new RejectedExecutionException();
        }
        void drain() {
            while (!queued.isEmpty()) queued.remove().run();
        }
    }
}
