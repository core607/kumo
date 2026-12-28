package kumo;

import java.sql.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.IntFunction;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static kumo.MysqlQueue.*;
import static org.junit.jupiter.api.Assertions.*;

/** Explicit integration suite. Run with python scripts/verify_mysql_queue.py. */
class MysqlQueueIT {
    private static final Duration TTL = Duration.ofSeconds(30);
    private static final String URL = System.getenv("KUMO_TEST_JDBC_URL");
    private static final String PASSWORD = System.getenv("KUMO_TEST_JDBC_PASSWORD");
    private static final MysqlQueue queue = replica();

    private static MysqlQueue replica() {
        return new MysqlQueue(() -> DriverManager.getConnection(URL, "kumo_test", PASSWORD));
    }

    @BeforeAll static void initializeEmptyDatabase() throws Exception {
        if (URL == null || !URL.matches("jdbc:mysql://127\\.0\\.0\\.1:[0-9]+/kumo_test_[0-9a-f]{16}\\?.+") ||
                PASSWORD == null) throw new IllegalStateException("Run scripts/verify_mysql_queue.py");
        try (var db = DriverManager.getConnection(URL, "kumo_test", PASSWORD);
             var stmt = db.createStatement(); var rs = stmt.executeQuery("SHOW TABLES")) {
            assertFalse(rs.next(), "Use an empty disposable database");
        }
        var config = Map.of("KUMO_JDBC_URL", URL, "KUMO_MYSQL_USER", "kumo_test", "KUMO_MYSQL_PASSWORD", PASSWORD);
        MysqlMigrations.prepare(config, true);
        MysqlMigrations.prepare(config, true);
    }

    private static <T> List<T> race(int clients, IntFunction<Callable<T>> operation) throws Exception {
        var barrier = new CyclicBarrier(clients);
        try (var pool = Executors.newFixedThreadPool(clients)) {
            var pending = new ArrayList<Future<T>>();
            for (int i = 0; i < clients; i++) {
                var call = operation.apply(i);
                pending.add(pool.submit(() -> {
                    barrier.await(10, TimeUnit.SECONDS);
                    return call.call();
                }));
            }
            var outcomes = new ArrayList<T>();
            for (var future : pending) outcomes.add(future.get(30, TimeUnit.SECONDS));
            return outcomes;
        }
    }

    private static NewBatch batch(String app, String key, String env) {
        return new NewBatch(app, "project", key, "初始请求", List.of(new NewTask(env, "配置 v1 𠮷")));
    }

    private static int used(String env, String app) throws SQLException {
        return replica().capacity(env).applications().get(app).used();
    }

    @Test void submissionIsAtomicScopedAndIdempotentAcrossControllers() throws Exception {
        queue.configure("idem", 0, 2, Map.of("a", 1, "A", 1));
        var submission = batch("a", "request", "idem");
        var accepted = race(8, i -> () -> replica().submit(submission));
        assertEquals(1, new HashSet<>(accepted).size());
        String id = accepted.getFirst();
        assertEquals(1, queue.tasks(id).size());
        assertEquals(id, queue.submit(new NewBatch("a", "project", "request", "初始请求",
                List.of(new NewTask("changed", "v2")))));
        assertThrows(Registry.Conflict.class, () -> queue.submit(new NewBatch("a", "project", "request",
                "different", submission.tasks())));
        var first = replica().claim("worker", TTL);
        assertEquals("配置 v1 𠮷", first.snapshot());
        assertEquals(id, first.batchId());
        assertTrue(queue.finish(first.lease(), "succeeded", "输出"));
        assertEquals("输出", replica().tasks(id).getFirst().result());
        var otherApp = queue.submit(batch("A", "request", "idem"));
        var otherProject = queue.submit(new NewBatch("a", "another", "request", "初始请求", submission.tasks()));
        assertEquals(3, Set.of(id, otherApp, otherProject).size());
        assertTrue(queue.cancel(queue.tasks(otherApp).getFirst().id()));
        assertTrue(queue.cancel(queue.tasks(otherProject).getFirst().id()));
        assertThrows(Registry.Conflict.class, () -> queue.submit(new NewBatch("a", "project", "atomic", "bad",
                List.of(new NewTask("idem", "1"), new NewTask("missing", "2")))));
        assertNull(queue.claim("worker", TTL));
        var retry = queue.submit(batch("a", "atomic", "idem"));
        assertTrue(queue.cancel(queue.tasks(retry).getFirst().id()));
    }

    @Test void noOverAllocationNoBorrowingAndNoDoubleRelease() throws Exception {
        assertThrows(IllegalArgumentException.class, () -> queue.configure("fixed", 0, 2, Map.of("a", 2, "b", 1)));
        var configured = race(2, i -> () -> {
            try {
                replica().configure("fixed", 0, 3, Map.of("a", 2, "b", 1, "off", 0));
                return true;
            } catch (Registry.Conflict expected) {
                return false;
            }
        });
        assertEquals(1, Collections.frequency(configured, true));
        assertThrows(Registry.Conflict.class, () -> queue.submit(batch("off", "zero", "fixed")));
        assertThrows(Registry.Conflict.class, () -> queue.submit(batch("unknown", "absent", "fixed")));
        for (int i = 0; i < 3; i++) queue.submit(batch("a", "n" + i, "fixed"));
        assertThrows(Registry.Conflict.class, () -> queue.configure("fixed", 1, 3, Map.of("a", 0)));
        var claims = race(8, i -> () -> replica().claim("replica" + i, TTL));
        var won = new ArrayList<>(claims.stream().filter(Objects::nonNull).toList());
        // SKIP LOCKED may leave some workers idle while the winning transaction holds a quota lock.
        for (Claim claim; (claim = queue.claim("poll", TTL)) != null;) won.add(claim);
        assertEquals(2, won.size());
        assertNotEquals(won.getFirst().lease().taskId(), won.getLast().lease().taskId());
        assertEquals(2, used("fixed", "a"));
        assertEquals(0, used("fixed", "b"));
        assertThrows(Registry.Conflict.class, () -> queue.configure("fixed", 1, 3, Map.of("a", 1)));
        assertThrows(Registry.Conflict.class, () -> queue.configure("fixed", 1, 3, Map.of("b", 1)));
        queue.submit(batch("b", "b1", "fixed"));
        var independent = replica().claim("other", TTL);
        assertEquals("b", independent.app());
        assertNull(queue.claim("blocked", TTL));
        var finished = race(5, i -> () -> replica().finish(won.getFirst().lease(), "succeeded", "done"));
        assertEquals(1, Collections.frequency(finished, true));
        assertEquals(1, used("fixed", "a"));
        assertTrue(queue.finish(queue.claim("next", TTL).lease(), "failed", null));
        assertTrue(queue.finish(won.getLast().lease(), "timeout", null));
        assertTrue(queue.finish(independent.lease(), "succeeded", "ok"));
        assertEquals(0, used("fixed", "a"));
        assertEquals(0, used("fixed", "b"));
        assertEquals(2, queue.configure("fixed", 1, 0, Map.of()).version());
    }

    @Test void queuedCancellationDoesNotConsumeASlotAndRunningCancellationFencesSuccess() throws Exception {
        queue.configure("cancel", 0, 1, Map.of("a", 1));
        queue.configure("second", 0, 1, Map.of("a", 1));
        var id = queue.submit(new NewBatch("a", "project", "branches", "both",
                List.of(new NewTask("cancel", "A"), new NewTask("second", "B"))));
        var tasks = queue.tasks(id);
        assertTrue(queue.cancel(tasks.getLast().id()));
        assertFalse(queue.cancel(tasks.getLast().id()));
        var live = queue.claim("owner", TTL).lease();
        assertTrue(queue.renew(live, TTL));
        assertFalse(queue.renew(new Lease(live.taskId(), live.attemptId(), "wrong", live.epoch()), TTL));
        assertFalse(queue.finish(new Lease(live.taskId(), "wrong", live.owner(), live.epoch()), "failed", null));
        assertTrue(replica().cancel(live.taskId()));
        assertFalse(queue.renew(live, TTL));
        assertFalse(queue.finish(live, "succeeded", "late"));
        assertEquals(1, used("cancel", "a"));
        assertEquals(0, used("second", "a"));
        assertTrue(queue.confirmCleanup(live));
        assertFalse(queue.confirmCleanup(live));
        assertEquals(0, used("cancel", "a"));
        assertTrue(queue.tasks(id).stream().allMatch(t -> t.status().equals("cancelled") && t.result() == null));
        assertNull(queue.claim("worker", TTL));
    }

    @Test void onlyTheCurrentRecoveryLeaseCanReleaseAnExpiredAttempt() throws Exception {
        queue.configure("lost", 0, 1, Map.of("a", 1));
        String batch = queue.submit(batch("a", "lost", "lost"));
        queue.submit(batch("a", "later", "lost"));
        var stale = queue.claim("worker", Duration.ofMillis(30));
        Thread.sleep(80);
        assertFalse(replica().renew(stale.lease(), TTL));
        assertFalse(replica().finish(stale.lease(), "succeeded", "late"));
        assertNull(replica().claim("worker", TTL));
        var first = replica().reclaim("worker", Duration.ofMillis(30));
        assertEquals(stale.lease().attemptId(), first.lease().attemptId());
        assertEquals("cleanup_pending", queue.tasks(batch).getFirst().status());
        assertEquals(1, used("lost", "a"));
        Thread.sleep(80);
        var owners = race(4, i -> () -> replica().reclaim("worker", TTL));
        assertEquals(1, owners.stream().filter(Objects::nonNull).count());
        var owner = owners.stream().filter(Objects::nonNull).findFirst().orElseThrow();
        assertTrue(owner.lease().epoch() > first.lease().epoch());
        assertFalse(queue.confirmCleanup(first.lease()));
        assertFalse(queue.finish(owner.lease(), "succeeded", "not permitted"));
        assertTrue(queue.renew(owner.lease(), TTL));
        assertNull(queue.claim("worker", TTL));
        assertTrue(queue.confirmCleanup(owner.lease()));
        assertEquals("interrupted", queue.tasks(batch).getFirst().status());
        assertEquals(0, used("lost", "a"));
        assertEquals(List.of("queued", "claimed", "reconciliation", "reconciliation", "interrupted"),
                queue.events(stale.lease().taskId()).stream().map(Event::kind).toList());
        assertTrue(queue.finish(queue.claim("worker", TTL).lease(), "succeeded", "next"));
    }

    @Test void unconfirmedCleanupRetainsCapacityAndRejectsLateProgress() throws Exception {
        queue.configure("orphan", 0, 1, Map.of("a", 1));
        String id = queue.submit(batch("a", "uncertain", "orphan"));
        var lease = queue.claim("worker", TTL).lease();
        assertTrue(queue.progress(lease, "started"));
        assertTrue(queue.progress(lease, "working"));
        assertThrows(IllegalArgumentException.class, () -> queue.progress(lease, "untrusted worker message"));
        assertTrue(queue.cleanupPending(lease));
        assertFalse(queue.progress(lease, "working"));
        assertFalse(queue.confirmCleanup(lease));
        assertEquals(1, used("orphan", "a"));
        var cleanup = replica().reclaim("watcher", TTL);
        assertTrue(queue.cancel(lease.taskId()));
        assertEquals(1, used("orphan", "a"));
        assertTrue(queue.confirmCleanup(cleanup.lease()));
        assertEquals(0, used("orphan", "a"));
        assertEquals("cancelled", queue.tasks(id).getFirst().status());
        assertEquals(List.of("queued", "claimed", "started", "working", "cleanup_unconfirmed",
                "reconciliation", "cancel_requested", "cancelled"),
                queue.events(lease.taskId()).stream().map(Event::kind).toList());
    }
}
