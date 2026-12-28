package kumo;

import java.nio.file.Path;
import java.nio.file.Files;
import java.util.Map;
import java.util.List;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static kumo.Access.*;
import static kumo.RunBook.*;
import static org.junit.jupiter.api.Assertions.*;

class RunBookTest {
    static class Service implements Directory, Runner {
        final BlockingQueue<Work> inbox = new LinkedBlockingQueue<>();
        final CountDownLatch gate = new CountDownLatch(1);
        final App app = new App("docs", "KUMO_CLIENT_DOCS", true, 2, List.of(
                new Route("p", "one", "writer", null, false),
                new Route("p", "two", "editor", null, false)), null);
        int version = 1;

        public String provider() { return "test"; }
        public String location() { return "local"; }
        public List<App> applications() { return List.of(app); }
        public Pin bind(String agent) {
            return new Pin(agent, version, "env", version, 5, "", agent + version);
        }
        public List<Target> resolve(App app, Request req) {
            if (req.node() != null) return Directory.super.resolve(app, req);
            return List.of(new Target("one", "doc", "4", "", null),
                    new Target("two", "doc", "4", "", null));
        }
        public Result run(Work work, Progress progress) {
            if (!progress.admitted()) return Result.failure();
            inbox.add(work);
            try {
                if (!gate.await(5, TimeUnit.SECONDS)) return Result.failure();
                return new Result("succeeded", "result", 0, null, null);
            } catch (InterruptedException stopped) {
                return Result.failure();
            }
        }
    }

    private static void settled(RunBook book) throws Exception {
        for (int i = 0; i < 300 && !book.idle(); i++) Thread.sleep(10);
        assertTrue(book.idle());
    }

    @Test
    void cancellationFencesLateSuccessAndProgress(@TempDir Path root) throws Exception {
        var service = new Service() {
            Progress observer;
            public Result run(Work work, Progress progress) {
                if (!progress.admitted()) return Result.failure();
                observer = progress;
                progress.stage("started");
                inbox.add(work);
                try { gate.await(5, TimeUnit.SECONDS); }
                catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
                progress.stage("working");
                return new Result("succeeded", "late private reply", 1, null, null);
            }
        };
        var book = new RunBook(root, service);
        var req = new Request("p", "r", "one", "private text", false, null, null);
        var batch = book.submit(service.app, "key", req, service);
        var work = service.inbox.poll(3, TimeUnit.SECONDS);
        assertNotNull(work);
        assertNull(book.cancel("other", work.runId()));
        assertEquals("cancelling", book.cancel(batch, work.runId()).get("status"));
        settled(book);
        var row = book.detail(batch, work.runId());
        assertEquals("cancelled", row.get("status"));
        assertEquals("started", row.get("stage"));
        assertFalse(row.containsKey("artifactId") || row.containsKey("output") || row.containsKey("instruction"));
        assertEquals(409, assertThrows(Denied.class, () -> book.cancel(batch, work.runId())).status);
        service.observer.pid(7);
        assertFalse(service.observer.admitted());
        assertEquals(row, book.detail(batch, work.runId()));
        var restored = new RunBook(root, service);
        assertEquals(JSON.valueToTree(row), JSON.valueToTree(restored.detail(batch, work.runId())));
        assertEquals(batch, restored.submit(service.app, "key", req, service));
        assertTrue(restored.idle());
    }

    @Test
    void revocationStopsOnlyTheAffectedNode(@TempDir Path root) throws Exception {
        var service = new Service() {
            volatile App current = app;
            public List<App> applications() { return List.of(current); }
        };
        var book = new RunBook(root, service);
        var req = new Request("p", "r", null, "", false, null, null);
        var batch = book.submit(service.app, "both", req, service);
        assertNotNull(service.inbox.poll(3, TimeUnit.SECONDS));
        assertNotNull(service.inbox.poll(3, TimeUnit.SECONDS));
        service.current = new App("docs", "KUMO_CLIENT_DOCS", true, 2, List.of(service.app.routes().getFirst()), null);
        book.revoke(service);
        service.gate.countDown();
        settled(book);
        assertEquals(404, assertThrows(Denied.class, () -> book.read(service.current, batch)).status);
        assertEquals(403, assertThrows(Denied.class, () -> book.submit(service.current, "both", req, service)).status);
        var rows = book.summaries();
        assertEquals("succeeded", rows.getFirst().get("status"));
        assertEquals("cancelled", rows.getLast().get("status"));
    }

    @Test
    void recoveryReconcilesOnlyDispatchedJobsWithoutInventingExitTimes(@TempDir Path root) throws Exception {
        var service = new Service() {
            final Map<String,String> recovered = new java.util.HashMap<>();
            public void recover(String id, String attemptId) { recovered.put(id, attemptId); }
        };
        var active = new Step();
        var queued = new Step();
        var interrupted = new Step();
        active.startedAt = active.createdAt;
        interrupted.startedAt = interrupted.createdAt;
        interrupted.cancelling = true;
        for (var step : List.of(active, queued, interrupted)) {
            step.location = step == interrupted ? "local" : "kubernetes";
            step.pin = service.bind("writer");
            step.node = "one";
        }
        var batch = new Batch(1, "submitted", "docs", "key", new Request("p", "r", "one", "", false, null, null),
                List.of(active, queued, interrupted));
        var path = Files.createDirectory(root.resolve("submissions")).resolve("submitted.json");
        JSON.writeValue(path.toFile(), batch);
        var book = new RunBook(root, service);
        assertEquals(Map.of(active.id, active.attemptId), service.recovered);
        assertEquals("failed", book.detail(batch.id(), active.id).get("status"));
        assertFalse(book.detail(batch.id(), queued.id).containsKey("startedAt"));
        assertTrue(book.summaries().stream().noneMatch(row -> row.containsKey("finishedAt")));
        assertEquals("cleanup_pending", book.detail(batch.id(), interrupted.id).get("status"));
        assertTrue(service.inbox.isEmpty());
    }

    @Test
    void parallelAdmissionAndQueuedPin(@TempDir Path root) throws Exception {
        var service = new Service();
        var book = new RunBook(root, service);
        try {
            var both = new Request("p", "r", null, "", false, null, null);
            var first = book.submit(service.app, "first", both, service);
            assertNotNull(service.inbox.poll(2, TimeUnit.SECONDS));
            assertNotNull(service.inbox.poll(2, TimeUnit.SECONDS));
            assertTrue(book.read(service.app, first).stream().allMatch(s -> s.status().equals("running")));
            assertEquals(409, assertThrows(Denied.class, () -> book.submit(service.app, "x", both, service)).status);
            var fresh = new Request("p", "r", "one", "", true, null, null);
            var next = book.submit(service.app, "restart", fresh, service);
            assertEquals("queued", book.read(service.app, next).getFirst().status());
            service.version++;
            service.gate.countDown();
            var pinned = service.inbox.poll(2, TimeUnit.SECONDS);
            assertEquals("writer1", pinned.pin().guidance());
            assertEquals(1, pinned.pin().environmentVersion());
            assertTrue(pinned.history().isEmpty());
            assertNotEquals(book.read(service.app, first).getFirst().sessionId(),
                    book.read(service.app, next).getFirst().sessionId());
            book.submit(service.app, "new", fresh, service);
            assertEquals("writer2", service.inbox.poll(2, TimeUnit.SECONDS).pin().guidance());
            for (int i = 0; i < 200 && !book.idle(); i++) Thread.sleep(10);
            assertTrue(book.idle());
        } finally {
            service.gate.countDown();
            book.shutdown();
        }
    }
}
