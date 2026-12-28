package kumo;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class WorkerTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void streamExamplesMatchPython() throws Exception {
        var cases = JSON.readTree(Path.of("protocol/examples.json").toFile());
        assertTrue(cases.size() >= 6);
        for (var sample : cases) {
            var input = JSON.treeToValue(sample.get("request"), Attempt.class);
            assertEquals(sample.get("request"), JSON.readTree(input.encode()));
            var stream = new Attempt.Events(input);
            String actual;
            try {
                for (var event : sample.get("events")) stream.accept(JSON.writeValueAsBytes(event));
                actual = stream.terminal().get("type").asText();
            } catch (IOException invalid) {
                actual = "invalid";
            }
            assertEquals(sample.get("expected").asText(), actual, sample.get("name").asText());
        }
    }

    @Test
    void usageSurvivesRestartOnlyForCommittedResults(@TempDir Path dir) throws Exception {
        var backend = new Execution("local-test", "probe", (request, stream) -> {
            var result = (com.fasterxml.jackson.databind.node.ObjectNode)
                    JSON.readTree(request.event("result", "output", "draft"));
            result.putObject("usage").put("inputTokens", 0).put("outputTokens", 31);
            stream.accept(JSON.writeValueAsBytes(result));
            if (!request.action().equals("draft")) throw new IOException("Exit failed");
            return 42;
        });
        var demo = new Demo(dir, backend);
        String id = read(demo).caseId();
        var pending = (Demo.Run) demo.request("POST", "/runs", "draft", 0, id).body();
        assertNull(pending.usage());
        var draft = read(demo).runs().getFirst();
        assertEquals(new Attempt.Usage(0, 31), draft.usage());
        demo.request("POST", "/runs", "ask", 1, id);
        var failed = read(demo).runs().getLast();
        assertEquals("failed", failed.status());
        assertNull(failed.usage());
        var restored = new Demo(dir);
        assertEquals(draft, restored.request("GET", "/runs/" + draft.id(), "", 0, null).body());
        assertEquals(List.of(draft, failed), read(restored).runs());
    }

    @Test
    void onlyApprovedTextAndDesignInstructionCrossLocations() throws Exception {
        var captured = new ArrayList<byte[]>();
        Execution.Transport capture = (request, stream) -> {
            captured.add(request.encode());
            stream.accept(request.event("result", "output", "design"));
            return 42;
        };
        for (String location : List.of("local-test", "job-test")) {
            var executor = new Execution(location, "probe", capture);
            for (String marker : List.of("approved-A", "approved-B")) {
                var drafts = List.of(new Demo.Draft(1, "old"), new Demo.Draft(2, marker));
                var state = new Demo.Snapshot("test", 2, "private", 2, drafts, List.of());
                var request = state.input("design", 2);
                var outcome = executor.run(request, stage -> {});
                assertEquals("succeeded", outcome.status());
                assertNull(outcome.usage());
                var wire = JSON.readTree(captured.getLast());
                assertEquals(marker, wire.get("inputText").asText());
                assertFalse(wire.has("history") || wire.has("feedback"));
                assertFalse(wire.toString().contains("old"));
            }
        }
        assertThrows(IllegalArgumentException.class, () -> new Attempt(1, "r", "a", "designer",
                "design", 2, "design", "v2", null, List.of(new Attempt.Turn("q", "a"))));
    }

    @Test
    void invalidAttemptCannotReviseTheLastDraft(@TempDir Path root) throws Exception {
        for (String fault : List.of("empty", "missing", "wrong", "failed", "repeated")) {
            var backend = new Execution("local-test", "probe", (request, stream) -> {
                if (request.action().equals("draft")) {
                    stream.accept(request.event("result", "output", "preserved"));
                } else {
                    assertEquals("preserved", request.inputText());
                    switch (fault) {
                        case "empty" -> stream.accept(request.event("result", "output", "  "));
                        case "wrong" -> {
                            var bytes = request.event("result", "output", "wrong version");
                            var node = JSON.readTree(bytes);
                            ((com.fasterxml.jackson.databind.node.ObjectNode) node).put("inputVersion", 0);
                            stream.accept(JSON.writeValueAsBytes(node));
                        }
                        case "failed" -> stream.accept(request.event("failed", "error", "sdk_error"));
                        case "repeated" -> {
                            stream.accept(request.event("result", "output", "unconfirmed"));
                            stream.accept(request.event("cancelled", null, null));
                        }
                    }
                }
                return 42;
            });
            var dir = java.nio.file.Files.createDirectory(root.resolve(fault));
            var demo = new Demo(dir, backend);
            String id = read(demo).caseId();
            assertEquals(202, demo.request("POST", "/runs", "draft", 0, id).status());
            assertEquals(1, read(demo).version());
            assertEquals(200, demo.request("POST", "/api/review", "return", 1, id).status());
            assertEquals(202, demo.request("POST", "/runs", "revise", 1, id).status());
            var state = read(demo);
            assertEquals("failed", state.runs().getLast().status());
            assertEquals(List.of(new Demo.Draft(1, "preserved")), state.drafts());
        }
    }

    private static Demo.Snapshot read(Demo demo) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            var state = (Demo.Snapshot) demo.request("GET", "/api/case", "", 0, null).body();
            if (!state.busy()) return state;
            Thread.sleep(10);
        }
        throw new AssertionError("Attempt did not settle");
    }

    @Test
    void offlineRevisionUsesFeedbackAndOriginalDraft() {
        var in = new Attempt(1, "r", "a", "analyst", "revise", 1,
                "每次最多 500 条", "订单号、金额。", "去掉金额", List.of());
        String output = Worker.respond(in);
        assertTrue(output.contains("订单号"));
        assertFalse(output.contains("金额"));
        assertTrue(output.contains("500"));
    }
}
