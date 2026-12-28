package kumo;

import com.fasterxml.jackson.databind.*;
import java.io.*;
import java.net.*;
import java.util.*;
import java.util.stream.Collectors;

import static java.nio.charset.StandardCharsets.UTF_8;

/** One administrative connection test, never a tool call. */
final class McpDiscovery {
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY, DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private final URI endpoint;
    private final String token;
    private String session, protocol;
    private int sequence;

    McpDiscovery(String url, String token, boolean mock) {
        try { endpoint = new URI(url); }
        catch (URISyntaxException bad) { throw new IllegalArgumentException(); }
        if (endpoint.getHost() == null || endpoint.getUserInfo() != null || endpoint.getQuery() != null
                || endpoint.getFragment() != null || endpoint.getPort() == 0 || endpoint.getPort() > 65535
                || !(mock ? "http".equals(endpoint.getScheme()) && "127.0.0.1".equals(endpoint.getHost())
                && endpoint.getPort() > 0 : "https".equals(endpoint.getScheme()))) throw new IllegalArgumentException();
        this.token = token;
    }

    List<McpCatalog.Tool> discover() {
        try {
            var result = post("initialize", Map.of("protocolVersion", "2025-11-25", "capabilities", Map.of(),
                    "clientInfo", Map.of("name", "Kumo", "version", "1")));
            protocol = result.path("protocolVersion").asText();
            if (!Set.of("2025-11-25", "2025-06-18", "2025-03-26").contains(protocol)
                    || !result.path("capabilities").path("tools").isObject()) throw new IOException();
            post("notifications/initialized", Map.of());
            var tools = new LinkedHashMap<String, McpCatalog.Tool>();
            String cursor = "";
            do {
                if (sequence > 8) throw new IOException();
                var page = post("tools/list", cursor.isEmpty() ? Map.of() : Map.of("cursor", cursor));
                if (!page.path("tools").isArray()) throw new IOException();
                for (var item : page.path("tools")) {
                    String name = item.path("name").textValue(), description = item.path("description").asText("");
                    var schema = item.path("inputSchema");
                    if (tools.size() >= 64 || name == null || !name.matches("[A-Za-z0-9_.-]{1,64}")
                            || tools.containsKey(name) || description.length() > 2048 || schema.toString().length() > 8192
                            || !"object".equals(schema.path("type").textValue())
                            || !token.isEmpty() && item.toString().contains(token)) throw new IOException();
                    tools.put(name, new McpCatalog.Tool(name, description, schema));
                }
                cursor = page.path("nextCursor").asText("");
            } while (!cursor.isEmpty());
            return List.copyOf(tools.values());
        } catch (IOException | RuntimeException failure) {
            throw new Registry.Conflict("无法完成 MCP 初始化或工具发现，请检查地址、认证和工具定义");
        }
    }

    private JsonNode post(String method, Map<String, Object> params) throws IOException {
        var connection = (HttpURLConnection) endpoint.toURL().openConnection(Proxy.NO_PROXY);
        connection.setConnectTimeout(3000);
        connection.setReadTimeout(4000);
        connection.setInstanceFollowRedirects(false);
        connection.setRequestMethod("POST");
        connection.setDoOutput(true);
        connection.setRequestProperty("Content-Type", "application/json");
        connection.setRequestProperty("Accept", "application/json, text/event-stream");
        if (!token.isEmpty()) connection.setRequestProperty("Authorization", "Bearer " + token);
        if (session != null) connection.setRequestProperty("MCP-Session-Id", session);
        if (protocol != null) connection.setRequestProperty("MCP-Protocol-Version", protocol);
        var request = JSON.createObjectNode().put("jsonrpc", "2.0").put("method", method);
        request.set("params", JSON.valueToTree(params));
        boolean notification = method.startsWith("notifications/");
        if (!notification) request.put("id", ++sequence);
        try {
            var bytes = JSON.writeValueAsBytes(request);
            connection.setFixedLengthStreamingMode(bytes.length);
            try (var out = connection.getOutputStream()) { out.write(bytes); }
            if (connection.getResponseCode() != (notification ? 202 : 200)) throw new IOException();
            if (notification) return null;
            if (method.equals("initialize")) {
                session = connection.getHeaderField("MCP-Session-Id");
                if (session != null && !session.matches("[!-~]{1,256}")) throw new IOException();
            }
            String mime = connection.getContentType().split(";", 2)[0].strip();
            try (var in = new BufferedInputStream(connection.getInputStream())) {
                if (mime.equalsIgnoreCase("application/json")) {
                    var data = in.readNBytes(131073);
                    if (data.length > 131072) throw new IOException();
                    return result(JSON.readTree(data));
                }
                if (!mime.equalsIgnoreCase("text/event-stream")) throw new IOException();
                var frame = new ByteArrayOutputStream();
                for (int i = 0, previous = 0; i < 131072; i++) {
                    int b = in.read();
                    if (b < 0) break;
                    if (b == '\r') continue;
                    if (b == '\n' && previous == '\n') {
                        var data = frame.toString(UTF_8).lines().filter(s -> s.startsWith("data:"))
                                .map(s -> s.substring(5)).collect(Collectors.joining("\n"));
                        frame.reset();
                        if (!data.isBlank()) {
                            var message = JSON.readTree(data);
                            if (message.has("id")) return result(message);
                        }
                    } else frame.write(b);
                    previous = b;
                }
                throw new IOException();
            }
        } finally {
            connection.disconnect();
        }
    }

    private JsonNode result(JsonNode reply) throws IOException {
        if (!"2.0".equals(reply.path("jsonrpc").textValue()) || !reply.path("id").isInt()
                || reply.get("id").intValue() != sequence || reply.has("error") || !reply.path("result").isObject())
            throw new IOException();
        return reply.get("result");
    }
}
