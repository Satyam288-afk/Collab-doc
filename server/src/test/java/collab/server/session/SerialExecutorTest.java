package collab.server.session;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class SerialExecutorTest {

    private final ExecutorService pool = Executors.newFixedThreadPool(8);
    private final SerialExecutor serial = new SerialExecutor(pool);

    @AfterEach
    void close() {
        pool.shutdownNow();
    }

    @Test
    void runsOneTaskAtATimeAndKeepsEachCallersOrder() throws InterruptedException {
        int callers = 8;
        int perCaller = 5_000;
        List<int[]> seen = new ArrayList<>();
        AtomicBoolean busy = new AtomicBoolean();
        AtomicBoolean overlapped = new AtomicBoolean();
        CountDownLatch done = new CountDownLatch(callers * perCaller);
        for (int c = 0; c < callers; c++) {
            int caller = c;
            pool.execute(() -> {
                for (int i = 0; i < perCaller; i++) {
                    int number = i;
                    serial.execute(() -> {
                        overlapped.compareAndSet(false, !busy.compareAndSet(false, true));
                        seen.add(new int[] {caller, number});
                        busy.set(false);
                        done.countDown();
                    });
                }
            });
        }
        assertTrue(done.await(20, TimeUnit.SECONDS));
        assertTrue(!overlapped.get());
        int[] next = new int[callers];
        for (int[] task : seen) {
            assertEquals(next[task[0]]++, task[1]);
        }
    }

    @Test
    void failingTaskDoesNotStopTheNext() throws InterruptedException {
        CountDownLatch ran = new CountDownLatch(1);
        serial.execute(() -> {
            throw new IllegalStateException("expected by this test");
        });
        serial.execute(ran::countDown);
        assertTrue(ran.await(5, TimeUnit.SECONDS));
    }
}
