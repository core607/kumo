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
        assertEquals(new Worker.Input("design", 2, "approved", null, null), ready.input("design", 2));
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
        assertEquals("", run.finishedAt());
        var state = read(restored);
        assertEquals(List.of(run), state.runs());
        assertTrue(state.drafts().isEmpty());
    }

    private static Demo.Snapshot read(Demo demo) throws Exception {
        return (Demo.Snapshot) demo.request("GET", "/api/case", "", 0, null).body();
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
