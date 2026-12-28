package kumo;

import org.junit.jupiter.api.Test;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

class MysqlCompletionTest {
    @Test void aLateLeaseFailureCannotInterruptTerminalPersistence() throws Exception {
        var ended = new CountDownLatch(1);
        var writing = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var interrupted = new AtomicBoolean();
        Thread writer = Thread.startVirtualThread(() -> {
            MysqlRuns.stopHeartbeat(ended);
            writing.countDown();
            try { release.await(); }
            catch (InterruptedException late) { interrupted.set(true); }
        });
        try {
            assertTrue(writing.await(4, TimeUnit.SECONDS));
            MysqlRuns.interruptRunning(ended, writer);
        } finally {
            release.countDown();
            writer.join();
        }
        assertFalse(interrupted.get());
    }

    @Test void aLostLeaseStillInterruptsAnActiveWorker() throws Exception {
        var ended = new CountDownLatch(1);
        var cancelled = new CountDownLatch(1);
        var worker = Thread.startVirtualThread(() -> {
            try { ended.await(); }
            catch (InterruptedException stopped) { cancelled.countDown(); }
        });
        try {
            MysqlRuns.interruptRunning(ended, worker);
            assertTrue(cancelled.await(4, TimeUnit.SECONDS));
        } finally {
            ended.countDown();
            worker.join();
        }
    }
}
