package kumo;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.*;
import com.sun.net.httpserver.HttpExchange;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;

import static kumo.RunBook.*;

/** The business caller can choose an authorized node, never a worker or a conversation. */
final class Access {
    static final ObjectMapper JSON = new ObjectMapper()
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS);

    record Route(String projectId, String node, String agentId, String source, boolean allowMaterial) {}
    record App(String id, String credential, boolean enabled, int quota, List<Route> routes, Lookup lookup) {
        Optional<Route> findRoute(String project, String node) {
            return routes.stream().filter(r -> r.projectId.equals(project) && r.node.equals(node)).findFirst();
        }
        Route route(String project, String node) {
            return findRoute(project, node).orElseThrow(() -> new Denied(403, "节点未授权"));
        }
        boolean owns(String project) {
            return routes.stream().anyMatch(r -> r.projectId.equals(project));
        }
    }
    record Request(String projectId, String requirementId, String node, String instruction, boolean restart,
                   String intent, String artifactId) {
        Request {
            identifier(projectId);
            identifier(requirementId);
            if (node != null) identifier(node);
            if (artifactId != null) identifier(artifactId);
            if (instruction == null) instruction = "";
            require(instruction.length() <= 12000 && StandardCharsets.UTF_8.newEncoder().canEncode(instruction));
            if (intent == null) intent = "write";
            require(Set.of("ask", "write").contains(intent));
        }
    }
    record Target(String node, String title, String revision, String material, String artifactId) {}
    interface Directory {
        List<App> applications();
        Pin bind(String agent);
        default List<Target> resolve(App app, Request request) {
            if (app.lookup != null) return app.lookup.resolve(app, request);
            require(request.node != null);
            return List.of(new Target(request.node, request.requirementId, "", "", request.artifactId));
        }
    }

    static void identifier(String id) {
        require(id != null && id.matches("[A-Za-z0-9][A-Za-z0-9_.:-]{0,119}"));
    }

    static void require(boolean ok) {
        if (!ok) throw new Denied(400, "请求字段无效");
    }

    static final class Denied extends RuntimeException {
        final int status;
        Denied(int status, String reason) { super(reason); this.status = status; }
    }

    final RunBook book;

    Access(RunBook book) { this.book = book; }

    private static String header(HttpExchange exchange, String key) {
        var values = exchange.getRequestHeaders().get(key);
        return values != null && values.size() == 1 ? values.getFirst() : "";
    }

    private App authenticate(String auth, Directory directory) {
        App match = null;
        for (App app : directory.applications()) {
            if (!app.credential.matches("KUMO_CLIENT_[A-Z0-9_]{1,48}")) continue;
            String key = System.getenv(app.credential);
            if (key == null || key.length() < 16 || key.isBlank()) continue;
            if (MessageDigest.isEqual(("Bearer " + key).getBytes(StandardCharsets.UTF_8),
                    auth.getBytes(StandardCharsets.UTF_8))) {
                if (match != null) throw new Denied(403, "应用凭证冲突");
                match = app;
            }
        }
        if (match == null || !match.enabled) throw new Denied(401, "应用未认证");
        return match;
    }

    void handle(HttpExchange exchange) throws IOException {
        int status;
        Object body;
        try {
            Directory directory = book.directory.get();
            App app = authenticate(header(exchange, "Authorization"), directory);
            String path = exchange.getRequestURI().getRawPath();
            String method = exchange.getRequestMethod();
            require(exchange.getRequestURI().getRawQuery() == null);
            if (path.equals("/runs") && method.equals("POST")) {
                require(header(exchange, "Content-Type").split(";", 2)[0].trim().equalsIgnoreCase("application/json"));
                String key = header(exchange, "Idempotency-Key");
                identifier(key);
                byte[] bytes = exchange.getRequestBody().readNBytes(65537);
                require(bytes.length <= 65536);
                Request request = JSON.readValue(bytes, Request.class);
                require(request != null);
                if (!app.owns(request.projectId)) throw new Denied(403, "项目未授权");
                body = Map.of("runId", book.submit(app, key, request, directory));
                status = 202;
            } else if (path.startsWith("/runs/") && method.equals("GET")) {
                body = book.read(app, path.substring(6));
                status = 200;
            } else throw new Denied(404, "未找到接口");
        } catch (Denied denied) {
            status = denied.status;
            body = Map.of("error", denied.getMessage());
        } catch (com.fasterxml.jackson.core.JsonProcessingException invalid) {
            status = 400;
            body = Map.of("error", "请求格式错误");
        } catch (IOException | RuntimeException unavailable) {
            status = 503;
            body = Map.of("error", "无法受理，请使用相同请求标识重试");
        }
        byte[] response = JSON.writeValueAsBytes(body);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(status, response.length);
        exchange.getResponseBody().write(response);
    }
}
