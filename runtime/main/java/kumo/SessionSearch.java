package kumo;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import java.util.regex.Pattern;

/** Search only the business object selected from the caller's authorized run summaries. */
final class SessionSearch {
    @FunctionalInterface
    interface Reader {
        Map<String, Object> detail(String caseId, String id) throws IOException;
    }

    private static final int SIZE = 10;
    private static final List<String> FIELDS = List.of("caseId", "id", "sourceId", "appId", "projectId", "requirementId",
            "node", "sessionId", "role", "agentId", "agentVersion", "action", "status", "startedAt", "createdAt",
            "nodeName", "appName", "agentName", "projectName", "businessTitle", "reviewSequence", "inputVersion",
            "inputArtifact", "artifactId", "version");

    private static String text(JsonNode body, String key, int limit) {
        String value = body.path(key).textValue();
        if (value == null || value.length() > limit || !StandardCharsets.UTF_8.newEncoder().canEncode(value))
            throw new IllegalArgumentException();
        return value;
    }

    private static String first(Map<?, ?> row, String... keys) {
        for (String key : keys) if (row.get(key) instanceof String s && !s.isEmpty()) return s;
        return "";
    }

    // Mirrors objectKey in KumoSessionList. A direct invocation has no business application.
    private record Scope(String app, String project, String object, boolean direct) {
        static Scope of(Map<String, Object> row) {
            String app = first(row, "appId");
            boolean direct = app.isEmpty() && "invoke".equals(row.get("action"));
            return new Scope(app, first(row, "projectId"),
                    first(row, "requirementId", direct ? "sessionId" : "sourceId", "caseId"), direct);
        }
    }

    private static long time(Map<String, Object> row) {
        String at = first(row, "startedAt", "createdAt");
        return at.isEmpty() ? 0 : Instant.parse(at).toEpochMilli();
    }

    static Map<String, Object> search(JsonNode body, List<Map<String, Object>> summaryRows, Reader reader) throws IOException {
        if (body == null || !body.isObject() || body.size() != 6 || !body.path("page").isInt())
            throw new IllegalArgumentException();
        String caseId = text(body, "caseId", 128), id = text(body, "id", 128);
        String node = text(body, "node", 128), session = text(body, "sessionId", 256);
        String query = text(body, "query", 128).strip();
        int requested = body.get("page").intValue();
        if (caseId.isBlank() || id.isBlank() || requested < 1) throw new IllegalArgumentException();
        var anchors = summaryRows.stream().filter(r -> caseId.equals(r.get("caseId")) && id.equals(r.get("id"))).toList();
        if (anchors.size() != 1) return Map.of("page", 1, "pageSize", SIZE, "total", 0, "items", List.of());

        var scope = Scope.of(anchors.getFirst());
        var rows = summaryRows.stream().filter(r -> scope.equals(Scope.of(r)))
                .filter(r -> node.isEmpty() || node.equals(first(r, "node", "agentId", "role")))
                .filter(r -> session.isEmpty() || session.equals(r.get("sessionId")))
                .sorted(Comparator.comparingLong(SessionSearch::time).reversed()).toList();
        Pattern match = query.isEmpty() ? null :
                Pattern.compile(query, Pattern.LITERAL | Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
        int total = match == null ? rows.size() : 0;
        if (match == null) {
            int start = (number(requested, total) - 1) * SIZE;
            rows = rows.subList(start, Math.min(start + SIZE, total));
        }
        var items = new ArrayList<Map<String, Object>>();
        for (var row : rows) {
            var detail = reader.detail(first(row, "caseId"), first(row, "id"));
            if (detail == null || !scope.equals(Scope.of(detail)) || !sameRun(row, detail))
                throw new Registry.Conflict("会话记录已变化，请刷新后重试");
            var item = summarize(row, detail, match);
            if (item == null) continue;
            if (match != null) {
                // Keep the last matching page until the requested page exists, then count later hits.
                int index = total++;
                if (index / SIZE >= requested) continue;
                if (index % SIZE == 0) items.clear();
            }
            items.add(item);
        }
        return Map.of("page", number(requested, total), "pageSize", SIZE, "total", total, "items", items);
    }

    private static boolean sameRun(Map<String, Object> row, Map<String, Object> detail) {
        for (String key : List.of("caseId", "id", "sessionId", "node", "role", "agentId", "attemptId", "artifactId",
                "version", "inputArtifact", "requirementId", "sourceId")) {
            if (!Objects.equals(row.get(key), detail.get(key))) return false;
        }
        return true;
    }

    private static int number(int requested, int total) {
        return Math.min(requested, Math.max(1, Math.ceilDiv(total, SIZE)));
    }

    private static Map<String, Object> summarize(Map<String, Object> row, Map<String, Object> detail, Pattern match) {
        var result = new LinkedHashMap<String, Object>();
        for (String key : FIELDS) {
            Object value = row.get(key);
            if (value instanceof String || value instanceof Number) result.put(key, value);
        }
        if (row.get("diagnostic") instanceof Execution.Diagnostic d) result.put("diagnostic", d);
        if (row.get("usage") instanceof Attempt.Usage usage) result.put("usage", usage);
        if (row.get("usage") instanceof Map<?, ?> usage && usage.get("inputTokens") instanceof Number in
                && usage.get("outputTokens") instanceof Number out)
            result.put("usage", Map.of("inputTokens", in, "outputTokens", out));
        boolean hit = match == null;
        for (String key : List.of("instruction", "output")) {
            String raw = first(detail, key);
            String summary = first(row, key + "Summary");
            int index = find(match, raw);
            if (index < 0 && !summary.isBlank()) {
                raw = summary;
                index = find(match, raw);
            }
            hit |= index >= 0;
            if (!raw.isEmpty()) result.put(key, excerpt(raw, index));
        }
        if (match != null) {
            String input = first(detail, "inputText");
            int index = find(match, input);
            if (index >= 0) {
                result.put("inputExcerpt", excerpt(input, index));
                hit = true;
            }
        }
        if (detail.get("reviewEvents") instanceof List<?> events) {
            var decisions = new ArrayList<Map<String, Object>>();
            for (var value : events) if (value instanceof Map<?, ?> event) {
                String note = first(event, "note");
                int index = find(match, note);
                hit |= index >= 0;
                decisions.add(Map.of("action", event.get("action"), "sequence", event.get("sequence"),
                        "version", event.get("version"), "note", excerpt(note, index)));
            }
            result.put("reviewEvents", decisions);
        }
        return hit ? result : null;
    }

    private static int find(Pattern pattern, String text) {
        if (pattern == null) return -1;
        var matcher = pattern.matcher(text);
        return matcher.find() ? matcher.start() : -1;
    }

    private static String excerpt(String text, int index) {
        int start = Math.max(0, index - 48), end = Math.min(text.length(), start + 224);
        if (start > 0 && Character.isLowSurrogate(text.charAt(start))) start--;
        if (end < text.length() && Character.isLowSurrogate(text.charAt(end))) end--;
        return (start == 0 ? "" : "…") + text.substring(start, end) + (end == text.length() ? "" : "…");
    }
}
