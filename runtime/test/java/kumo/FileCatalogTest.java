package kumo;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static kumo.Access.*;
import static kumo.RunBook.*;
import static org.junit.jupiter.api.Assertions.*;

class FileCatalogTest {
    static class Service implements Directory, Runner {
        final BlockingQueue<Work> inbox = new LinkedBlockingQueue<>();
        final CountDownLatch gate = new CountDownLatch(1);
        final App app = new App("docs", "KUMO_CLIENT_DOCS", true, 2, List.of(
                new Route("p", "one", "writer", null, false),
                new Route("p", "two", "editor", null, false)), null);
        int version = 1;

        public String provider() { return "test"; }
        public List<App> applications() { return List.of(app); }
        public Pin bind(String agent) {
            return new Pin(agent, version, "env", version, 5, "", agent + version);
        }
        public List<Target> resolve(App app, Request req) {
            if (req.node() != null) return Directory.super.resolve(app, req);
            return List.of(new Target("one", "doc", "4", "", null),
                    new Target("two", "doc", "4", "", null));
        }
        public String location() { return "local"; }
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

    private static void idle(RunBook book) throws InterruptedException {
        for (int i = 0; i < 200 && !book.idle(); i++) Thread.sleep(10);
        assertTrue(book.idle());
    }

    @Test
    void invalidCatalogDisclosesNothingAndRecovers(@TempDir Path root) throws Exception {
        Path file = root.resolve("catalog.json");
        var service = new Service();
        var app = service.app;
        for (String bad : List.of("{\"private\":\"sensitive\"}", "{", "null",
                JSON.writeValueAsString(new LocalAccess.Settings(List.of(app), List.of())))) {
            Files.writeString(file, bad);
            var denied = assertThrows(Denied.class, () -> LocalAccess.load(file));
            assertEquals(503, denied.status);
            assertEquals("接入配置不可用", denied.getMessage());
        }
        var valid = new LocalAccess.Settings(List.of(app), List.of(service.bind("writer"), service.bind("editor")));
        Files.write(file, JSON.writeValueAsBytes(valid));
        assertEquals(valid, LocalAccess.load(file));
        Files.delete(file);
        assertEquals(503, assertThrows(Denied.class, () -> LocalAccess.load(file)).status);
    }

    @Test
    void lookupOutsideLockCannotAdmitStaleBindings(@TempDir Path root) throws Exception {
        var current = new AtomicReference<Directory>();
        var service = new Service() {
            RunBook book;
            public List<Target> resolve(App app, Request request) {
                assertFalse(Thread.holdsLock(book));
                version++;
                current.set(new LocalAccess.Settings(List.of(app), List.of(bind("writer"), bind("editor"))));
                return super.resolve(app, request);
            }
        };
        current.set(service);
        var book = service.book = new RunBook(root, current::get, service);
        service.gate.countDown();
        var req = new Request("p", "r", "one", "private", false, null, null);
        var denied = assertThrows(Denied.class, () -> book.submit(service.app, "a", req, service));
        assertEquals(409, denied.status);
        assertTrue(book.idle());
        book.submit(service.app, "a", req, current.get());
        idle(book);
        assertEquals(2, service.inbox.remove().pin().agentVersion());
        assertTrue(service.inbox.isEmpty());
    }

    @Test
    void revokedQueuedWorkNeverStarts(@TempDir Path root) throws Exception {
        var service = new Service();
        var app = new App("docs", "KUMO_CLIENT_DOCS", true, 1, service.app.routes(), null);
        var initial = new LocalAccess.Settings(List.of(app), List.of(service.bind("writer"), service.bind("editor")));
        var current = new AtomicReference<Directory>(initial);
        var book = new RunBook(root, current::get, service);
        var req = new Request("p", "r", "one", "", false, null, null);
        try {
            book.submit(app, "hold", new Request("p", "r", "two", "", false, null, null), initial);
            assertNotNull(service.inbox.poll(2, TimeUnit.SECONDS));
            String queued = book.submit(app, "queue", req, initial);
            assertEquals("queued", book.read(app, queued).getFirst().status());
            var reduced = new App(app.id(), app.credential(), true, 1, List.of(app.routes().getLast()), null);
            current.set(new LocalAccess.Settings(List.of(reduced), initial.agents()));
            service.gate.countDown();
            idle(book);
            assertTrue(service.inbox.isEmpty());
            assertEquals(404, assertThrows(Denied.class, () -> book.read(reduced, queued)).status);
            current.set(initial);
            assertEquals("failed", book.read(app, queued).getFirst().status());
        } finally {
            service.gate.countDown();
            book.shutdown();
        }
    }

    @Test
    void removingSourceBlocksDerivedTurnsAndStartsClean(@TempDir Path root) throws Exception {
        var service = new Service();
        service.gate.countDown();
        var app = new App("docs", "KUMO_CLIENT_DOCS", true, 2, List.of(service.app.routes().getFirst(),
                new Route("p", "two", "editor", "one", false)), null);
        var initial = new LocalAccess.Settings(List.of(app), List.of(service.bind("writer"), service.bind("editor")));
        var book = new RunBook(root, () -> initial, service);
        String id = book.submit(app, "draft", new Request("p", "r", "one", "", false, null, null), initial);
        idle(book);
        String ref = book.read(app, id).getFirst().artifactId();
        var handoff = new Request("p", "r", "two", "", false, null, ref);
        String design = book.submit(app, "design", handoff, initial);
        idle(book);
        var next = new Request("p", "r", "two", "next", false, null, null);
        String later = book.submit(app, "follow", next, initial);
        idle(book);
        var prior = book.read(app, design).getFirst().sessionId();
        assertEquals(prior, book.read(app, later).getFirst().sessionId());
        service.inbox.clear();
        var reopened = new RunBook(root, () -> service, service);
        for (String run : List.of(design, later))
            assertEquals(404, assertThrows(Denied.class, () -> reopened.read(service.app, run)).status);
        for (String key : List.of("design", "new"))
            assertEquals(403, assertThrows(Denied.class, () -> reopened.submit(service.app, key, handoff, service)).status);
        String fresh = reopened.submit(service.app, "fresh", next, service);
        idle(reopened);
        assertNotEquals(prior, reopened.read(service.app, fresh).getFirst().sessionId());
        assertTrue(service.inbox.remove().history().isEmpty());
    }

    @Test
    void parallelAdmissionAndQueuedPin(@TempDir Path root) throws Exception {
        var service = new Service();
        var book = new RunBook(root, () -> service, service);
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
            idle(book);
        } finally {
            service.gate.countDown();
            book.shutdown();
        }
    }
}
