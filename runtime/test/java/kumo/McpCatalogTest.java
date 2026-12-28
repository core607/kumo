package kumo;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

class McpCatalogTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Map<String, String> ENV = Map.of("KUMO_MOCK", "1");
    private HttpServer server;
    private final List<String> methods = Collections.synchronizedList(new ArrayList<>());
    private String url;

    @BeforeEach
    void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        url = "http://127.0.0.1:" + server.getAddress().getPort() + "/mcp";
        server.createContext("/mcp", exchange -> {
            try (exchange) {
                var input = JSON.readTree(exchange.getRequestBody());
                var headers = exchange.getRequestHeaders();
                String method = input.path("method").asText();
                methods.add(method);
                if (!"Bearer fixture".equals(headers.getFirst("Authorization"))) {
                    exchange.sendResponseHeaders(401, -1);
                    return;
                }
                boolean init = method.equals("initialize");
                if (!init && (!"session".equals(headers.getFirst("MCP-Session-Id"))
                        || !"2025-06-18".equals(headers.getFirst("MCP-Protocol-Version")))) {
                    exchange.sendResponseHeaders(400, -1);
                    return;
                }
                if (method.equals("notifications/initialized")) {
                    exchange.sendResponseHeaders(202, -1);
                    return;
                }
                var result = JSON.createObjectNode();
                if (init) {
                    exchange.getResponseHeaders().set("MCP-Session-Id", "session");
                    result.put("protocolVersion", "2025-06-18").putObject("capabilities").putObject("tools");
                } else {
                    boolean more = input.get("params").has("cursor");
                    if (!more) result.put("nextCursor", "second");
                    result.putArray("tools").addObject().put("name", more ? "write" : "read")
                            .putObject("inputSchema").put("type", "object");
                }
                var payload = JSON.writeValueAsString(Map.of("jsonrpc", "2.0", "id", input.get("id"), "result", result));
                if (!init) payload = ": ping\n\ndata: " + payload + "\n\n";
                exchange.getResponseHeaders().set("Content-Type", init ? "application/json" : "text/event-stream");
                exchange.sendResponseHeaders(200, payload.length());
                exchange.getResponseBody().write(payload.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            }
        });
        server.start();
    }

    @AfterEach void stop() { server.stop(0); }

    ObjectNode draft() {
        var body = JSON.createObjectNode().put("id", "").put("version", 0).put("action", "save")
                .put("name", "测试").put("url", url).put("enabled", true).put("token", "fixture");
        body.putArray("allowed").add("read");
        return body;
    }

    @Test
    void discoversWithAuthenticationAndPinsOnlySelectedTools(@TempDir Path data) throws Exception {
        var catalog = new McpCatalog(data, ENV);
        assertEquals(2, JSON.valueToTree(catalog.test(draft())).get("tools").size());
        assertEquals(List.of("initialize", "notifications/initialized", "tools/list", "tools/list"), methods);
        assertTrue(catalog.view().items().isEmpty());
        var service = catalog.publish(draft(), Set.of()).items().getFirst();
        String key = service.id() + ".read";
        assertEquals(List.of(key), catalog.tools());
        assertFalse(Files.readString(data.resolve("mcp.json")).contains("fixture"));
        assertFalse(JSON.writeValueAsString(catalog.view()).contains("fixture"));
        assertThrows(Registry.Conflict.class, () -> catalog.pin(List.of(service.id() + ".write")));
        var pins = catalog.pin(List.of(key));
        var env = new McpCatalog(data, ENV).environment(List.of(key), pins);
        var config = JSON.readTree(env.get("KUMO_MCP_CONFIG"));
        assertEquals(1, config.size());
        assertEquals("fixture", config.get(key).get("token").asText());
        var edit = draft().put("id", service.id()).put("version", 1).put("token", "");
        int calls = methods.size();
        assertThrows(Registry.Conflict.class, () -> catalog.test(edit.deepCopy().put("url", url + "/other")));
        assertEquals(calls, methods.size());
        edit.putArray("allowed");
        catalog.publish(edit, Set.of(key));
        assertThrows(Registry.Conflict.class, () -> catalog.environment(List.of(key), pins));
        assertTrue(catalog.tools().isEmpty());
    }

    @Test
    void rejectsUnapprovedGrantsAndBlocksDeletionOfReferencedTools(@TempDir Path data) throws Exception {
        var catalog = new McpCatalog(data, ENV);
        var forged = draft();
        forged.withArray("allowed").add("unknown");
        assertThrows(Registry.Conflict.class, () -> catalog.publish(forged, Set.of()));
        assertThrows(Registry.Conflict.class, () -> catalog.test(draft().put("token", "invalid")));
        assertThrows(IllegalArgumentException.class, () -> catalog.test(draft().put("url", "http://example.invalid")));
        var id = catalog.publish(draft(), Set.of()).items().getFirst().id();
        var action = JSON.createObjectNode().put("id", id).put("version", 1).put("action", "disable");
        var pins = catalog.pin(catalog.tools());
        catalog.publish(action, Set.of());
        assertTrue(catalog.tools().isEmpty());
        assertFalse(catalog.environment(List.of(id + ".read"), pins).isEmpty());
        action.put("version", 2).put("action", "delete");
        assertThrows(Registry.Conflict.class, () -> catalog.publish(action, pins.keySet()));
        catalog.publish(action, Set.of());
        assertThrows(Registry.Conflict.class, () -> catalog.environment(List.of(id + ".read"), pins));
    }
}
