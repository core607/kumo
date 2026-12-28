package kumo;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

class DemoTest {
    @Test
    void designSelectsOnlyTheApprovedArtifact() {
        var drafts = List.of(new Demo.Draft(1, "old"), new Demo.Draft(2, "approved"));
        var waiting = new Demo.Snapshot("fixture", 2, "private feedback", 0, drafts, List.of());
        assertNull(waiting.input("design", 2));
        var ready = new Demo.Snapshot("fixture", 2, "private feedback", 2, drafts, List.of());
        assertNull(ready.input("design", 1));
        Attempt request = ready.input("design", 2);
        assertEquals("approved", request.inputText());
        assertTrue(request.history().isEmpty());
        assertNull(request.feedback());
    }

    @Test
    void interruptedAttemptStaysFailedOnReplay(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve("case.json"), """
                {"version":0,"feedback":"","approved":0,"drafts":[],"runs":[
                  {"id":"run-1","action":"draft","role":"analyst","status":"running",
                   "inputVersion":0,"instruction":"draft","pid":0,"startedAt":"2026-01-01T00:00:00Z",
                   "finishedAt":"","output":""}]}
                """);
        var upgraded = read(new Demo(dir));
        assertFalse(upgraded.caseId().isBlank());
        var restored = new Demo(dir);
        assertEquals(upgraded, read(restored));
        assertEquals(409, restored.request("POST", "/runs", "draft", 0, "other").status());
        var reply = restored.request("POST", "/runs", "draft", 0, upgraded.caseId());
        assertEquals(200, reply.status());
        var run = (Demo.Run) reply.body();
        assertEquals("failed", run.status());
        assertEquals("interrupted", run.diagnostic().code());
        assertEquals("", run.finishedAt());
        var state = read(restored);
        assertEquals(List.of(run), state.runs());
        assertTrue(state.drafts().isEmpty());
    }

    private static Demo.Snapshot read(Demo demo) throws Exception {
        return (Demo.Snapshot) demo.request("GET", "/api/case", "", 0, null).body();
    }

    @Test
    void restartDoesNotCertifyUnconfirmedLocalCleanup(@TempDir Path dir) throws Exception {
        assertEquals("cleanup_pending", Execution.Outcome.recovered("cancelling", "local").status());
        var demo = new Demo(dir, new Execution("local", "fixture", (input, events) -> {
            throw new Execution.CleanupPending();
        }));
        var id = demo.snapshot().caseId();
        demo.request("POST", "/runs", "draft", 0, id);
        for (int i = 0; i < 200 && demo.snapshot().runs().getLast().status().equals("running"); i++) Thread.sleep(10);
        var run = demo.snapshot().runs().getLast();
        assertEquals("cleanup_pending", run.status());
        assertEquals("", run.finishedAt());
        assertEquals(run, new Demo(dir).snapshot().runs().getLast());
    }

    @Test
    void cancellationBeforePidReportStillPersists(@TempDir Path dir) throws Exception {
        var launched = new java.util.concurrent.CountDownLatch(1);
        var fake = new Execution("local", "test", (input, events) -> {
            launched.countDown();
            try {
                Thread.sleep(5000);
            } catch (InterruptedException expected) {
                Thread.currentThread().interrupt();
            }
            events.started(77);
            events.accept(input.event("result", "output", "late"));
            return 77;
        });
        var demo = new Demo(dir, fake);
        String id = read(demo).caseId();
        var first = (Demo.Run) demo.request("POST", "/runs", "draft", 0, id).body();
        assertTrue(launched.await(3, java.util.concurrent.TimeUnit.SECONDS));
        assertEquals(202, demo.request("POST", "/runs/" + first.id() + "/cancel", "cancel", 0, id).status());
        for (int i = 0; i < 200 && read(demo).busy(); i++) Thread.sleep(10);
        var state = read(demo);
        assertEquals("cancelled", state.runs().getLast().status());
        assertEquals(0, state.version());
        assertEquals(state, read(new Demo(dir)));
    }

    @Test
    void sameVersionInAnotherDirectoryIsNotTheReviewedCase(@TempDir Path root) throws Exception {
        var a = Files.createDirectory(root.resolve("a"));
        var b = Files.createDirectory(root.resolve("b"));
        var first = read(new Demo(a));
        assertEquals(first.caseId(), read(new Demo(a)).caseId());
        var other = new Demo(b);
        var original = read(other);
        assertNotEquals(first.caseId(), original.caseId());
        assertEquals(409, other.request("POST", "/runs", "draft", 0, first.caseId()).status());
        assertEquals(409, other.request("POST", "/runs", "draft", 0, null).status());
        assertEquals(original, read(other));
    }
}
