package kumo;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class SessionSearchTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    private static ObjectNode body() {
        return JSON.createObjectNode().put("caseId", "batch1").put("id", "r1").put("page", 1)
                .put("node", "").put("sessionId", "").put("query", "");
    }

    private static Map<String, Object> row(int i) {
        return new HashMap<>(Map.of("caseId", "batch" + i, "id", "r" + i, "appId", "work", "projectId", "library",
                "requirementId", "same", "node", "analysis", "sessionId", "session", "agentId", "writer",
                "createdAt", Instant.ofEpochSecond(i).toString()));
    }

    @Test
    void newestFirstReadsOnlyTheSelectedPageAndClampsAfterTheLastPage() throws Exception {
        var rows = new ArrayList<Map<String, Object>>();
        for (int i = 1; i <= 13; i++) rows.add(row(i));
        var reads = new ArrayList<String>();
        SessionSearch.Reader reader = (batch, id) -> {
            reads.add(id);
            var detail = row(Integer.parseInt(id.substring(1)));
            detail.put("output", "a".repeat(223) + "🚀" + "z".repeat(400_000));
            return detail;
        };
        var first = JSON.valueToTree(SessionSearch.search(body(), rows, reader));
        assertEquals(13, first.get("total").intValue());
        assertEquals(10, reads.size());
        assertEquals("r13", first.at("/items/0/id").asText());
        String output = first.at("/items/0/output").asText();
        assertTrue(output.endsWith("…") && output.length() < 230 && StandardCharsets.UTF_8.newEncoder().canEncode(output));
        reads.clear();
        var last = SessionSearch.search(body().put("page", Integer.MAX_VALUE), rows, reader);
        assertEquals(2, last.get("page"));
        assertEquals(List.of("r3", "r2", "r1"), reads);
        var search = body().put("query", "🚀");
        var hits = JSON.valueToTree(SessionSearch.search(search, rows, reader));
        assertEquals(13, hits.get("total").intValue());
        assertEquals(10, hits.get("items").size());
        assertEquals("r13", hits.at("/items/0/id").asText());
        var end = JSON.valueToTree(SessionSearch.search(search.put("page", 9), rows, reader));
        assertEquals(2, end.get("page").intValue());
        assertEquals("r3", end.at("/items/0/id").asText());
    }

    @Test
    void restrictsBeforeReadingAndRechecksTheLoadedRun() throws Exception {
        var rows = new ArrayList<>(List.of(row(1)));
        for (String key : List.of("appId", "projectId", "requirementId", "node", "sessionId")) {
            var other = row(rows.size() + 1);
            other.put(key, "other");
            rows.add(other);
            var swapped = row(1);
            swapped.put(key, "other");
            assertThrows(Registry.Conflict.class, () -> SessionSearch.search(body(), List.of(row(1)), (c, id) -> swapped));
        }
        var query = body().put("node", "analysis").put("sessionId", "session").put("query", "不存在");
        var result = SessionSearch.search(query, rows, (batch, id) -> {
            assertEquals("batch1", batch);
            return row(1);
        });
        assertEquals(0, result.get("total"));
        assertEquals(0, SessionSearch.search(body().put("id", "other"), rows, (a, b) -> fail()).get("total"));
    }

    @Test
    void literalSearchReturnsBoundedContextAndReviewDecisionsWithoutRawMaterial() throws Exception {
        var summary = row(1);
        summary.put("inputArtifact", "approved-v2");
        summary.put("output", "private");
        var detail = new HashMap<>(summary);
        String text = "private🚀" + "a".repeat(47) + "TeSt.*" + "z".repeat(400_000) + "private";
        detail.put("inputText", text);
        detail.put("output", text);
        detail.put("extra", "private");
        detail.put("reviewEvents", List.of(Map.of("action", "approve", "sequence", 5, "version", 2,
                "note", "批准材料", "extra", "private")));
        var result = JSON.valueToTree(SessionSearch.search(body().put("query", "test.*"), List.of(summary), (a, b) -> detail));
        assertTrue(result.at("/items/0/inputExcerpt").asText().contains("TeSt.*"));
        assertTrue(result.at("/items/0/output").asText().startsWith("…🚀"));
        assertEquals("approved-v2", result.at("/items/0/inputArtifact").asText());
        assertEquals("approve", result.at("/items/0/reviewEvents/0/action").asText());
        assertFalse(result.toString().contains("private"));
        assertTrue(result.toString().length() < 1400);
        assertEquals(1, SessionSearch.search(body().put("query", "批准"), List.of(summary), (a, b) -> detail).get("total"));
    }

    @Test
    void invalidQueriesNeverReachTheReader() {
        for (var bad : List.of(body().put("page", 0), body().put("page", 2.5), body().put("query", "x".repeat(129)),
                body().put("id", ""), body().put("node", true), body().put("sessionId", "\uD800"), body().put("extra", "")))
            assertThrows(IllegalArgumentException.class, () -> SessionSearch.search(bad, List.of(row(1)), (a, b) -> fail()));
    }
}
