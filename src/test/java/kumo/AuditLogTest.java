package kumo;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

class AuditLogTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    private static JsonNode query(AuditLog log, String filters) throws IOException {
        return JSON.valueToTree(log.page(JSON.readTree(filters)));
    }

    @Test
    void onlyTypedMetadataSurvivesRestartAndSearch(@TempDir Path data) throws IOException {
        var log = new AuditLog(data);
        log.append("editor", "配置", "发布", "writer", 200,
                Map.of("version", "1", "password", "private", "prompt", "private", "credential", "private"),
                Map.of("version", "2", "promptChanged", "true", "credentialChanged", "private", "passwordChanged", "true",
                        "model", "Bearer private", "enabled", "private", "permissions", "private", "token", "private"));
        assertFalse(Files.readString(data.resolve("audit/1.json")).contains("private"));
        var first = query(log, "{}").at("/items/0");
        assertEquals("1", first.at("/before/version").textValue());
        assertEquals("2", first.at("/after/version").textValue());
        assertEquals("true", first.at("/after/promptChanged").textValue());
        assertEquals("true", first.at("/after/passwordChanged").textValue());
        var fresh = new AuditLog(data);
        fresh.append("viewer", "账号", "登录", "系统", 401, null, null);
        assertEquals(401, query(fresh, "{}").at("/items/0/status").intValue());
        var filters = JSON.createObjectNode().put("actor", "DIT").put("module", "配置").put("action", "发布")
                .put("from", first.path("time").asText());
        assertEquals(first, query(fresh, filters.toString()).at("/items/0"));
        for (String key : new String[]{"actor", "module", "action"}) {
            assertEquals(0, query(fresh, filters.deepCopy().put(key, "其他").toString()).get("total").intValue());
        }
        var upper = JSON.createObjectNode().put("to", first.get("time").asText());
        assertEquals(0, query(fresh, upper.toString()).get("total").intValue());
    }

    @Test
    void quotaMetadataAdmitsOnlyBoundedSystemLabelsAndNumbers(@TempDir Path data) throws IOException {
        var log = new AuditLog(data);
        String label = "allocation:商城 (mall)";
        log.append("alice", "执行环境", "修改", "default", 200,
                Map.of(label, "2", "allocation:other", "private", "allocation:https://private", "1"),
                Map.of(label, "0", "allocation:商城 (mall)\\private", "0"));
        var event = query(new AuditLog(data), "{}").at("/items/0");
        assertEquals("2", event.path("before").path(label).asText());
        assertEquals("0", event.path("after").path(label).asText());
        assertFalse(Files.readString(data.resolve("audit/1.json")).contains("private"));
    }

    @Test
    void pagesKeepTheirSnapshotAcrossConcurrentAppends(@TempDir Path data) throws Exception {
        var log = new AuditLog(data);
        log.append("tester", "账号", "登录", "首次", 200, Map.of(), Map.of());
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var tasks = IntStream.range(0, 20).mapToObj(i -> pool.submit(() -> {
                log.append("tester", "账号", "登录", "test-" + i, 200, null, null);
                return null;
            })).toList();
            for (var task : tasks) task.get();
        }
        var page = query(log, "{}");
        assertEquals(20, page.get("items").size());
        assertEquals(21, page.get("snapshot").intValue());
        log.append("tester", "账号", "登录", "最新", 200, null, null);
        var next = query(log, "{\"page\":2,\"snapshot\":21}");
        assertEquals(1, next.get("items").size());
        assertEquals("首次", next.at("/items/0/target").textValue());
        assertEquals(22, query(log, "{}").get("total").intValue());
    }

    @Test
    void malformedQueriesAndFailedWritesNeverLookSuccessful(@TempDir Path data) throws IOException {
        var log = new AuditLog(data);
        for (var bad : new String[]{"null", "[]", "{\"other\":1}", "{\"actor\":true}", "{\"page\":0}",
                "{\"snapshot\":1}", "{\"from\":\"today\"}", "{\"page\":1.5}", "{\"to\":null}"})
            assertThrows(IllegalArgumentException.class, () -> query(log, bad));
        Files.createDirectory(data.resolve("audit/1.json"));
        assertThrows(IOException.class, () -> log.append("tester", "账号", "退出", "账号", 200, null, null));
        assertEquals(0, query(log, "{}").get("total").intValue());
    }
}
