package kumo;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.*;
import com.sun.net.httpserver.HttpExchange;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** Main verifies transport and origin. A business API credential cannot open an administrator session. */
record ConsoleApi(Execution execution, Registry registry, RunIndex index, Invocations direct,
                  Integrations integrations, ConsoleLogin login, AuditLog audit, boolean localDebug) {
    static final String ROOT = "/api/kumo";
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    Demo.Reply request(HttpExchange exchange, String path) throws IOException {
        try {
            return authorize(exchange, path);
        } catch (SecurityException denied) {
            return new Demo.Reply(403, Map.of("error", "没有此操作的权限"));
        } catch (Access.Denied denied) {
            return new Demo.Reply(denied.status, Map.of("error", denied.getMessage()));
        } catch (IllegalArgumentException invalid) {
            return invalid();
        }
    }

    private Demo.Reply authorize(HttpExchange exchange, String path) throws IOException {
        var uri = exchange.getRequestURI();
        if (uri.getRawQuery() != null || !uri.getPath().equals(uri.getRawPath())) return invalid();
        String route = path.substring(ROOT.length());
        var principal = login.identity(exchange);
        if ("GET".equals(exchange.getRequestMethod())) {
            if (principal == null) return ConsoleLogin.unauthorized();
            if (route.equals("/auth/session")) return ok(principal);
            return get(route, principal);
        }
        if (!"POST".equals(exchange.getRequestMethod())) return new Demo.Reply(405, Map.of("error","不支持该操作"));
        boolean authentication = route.startsWith("/auth/");
        if (principal == null && !authentication) return ConsoleLogin.unauthorized();
        var types = exchange.getRequestHeaders().get("Content-Type");
        if (types == null || types.size() != 1 || !types.getFirst().split(";", 2)[0].trim().equalsIgnoreCase("application/json"))
            return invalid();
        int limit = route.startsWith("/clusters") ? 524288
                : route.startsWith("/skills") || route.startsWith("/mcp") ? 65536 : 16384;
        var bytes = exchange.getRequestBody().readNBytes(limit + 1);
        if (bytes.length > limit) return invalid();
        JsonNode body;
        try { body = JSON.readTree(StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()); }
        catch (IOException malformed) { return invalid(); }
        if (body == null || !body.isObject()) return invalid();
        // The body can arrive after logout, password rotation or removal of a permission.
        if (!authentication && !principal.equals(login.identity(exchange))) return ConsoleLogin.unauthorized();
        if (route.equals("/audit/search")) {
            ConsolePermissions.require(principal, "audit.view");
            return ok(audit.page(body));
        }
        if (route.equals("/sessions/search")) {
            ConsolePermissions.require(principal, "sessions.view");
            return ok(SessionSearch.search(body, summaries(), this::run));
        }
        var result = new ConsoleAudit(this, principal, route, body).record(body, () -> {
            if (authentication) return login.post(exchange, route, body);
            if (!principal.equals(login.identity(exchange))) return ConsoleLogin.unauthorized();
            if (PlatformApi.accepts(route)) return ok(new PlatformApi(this, principal).write(route, body));
            ConsolePermissions.write(principal, route, body);
            return post(route, body, principal);
        });
        if (route.equals("/auth/login") && result.status() == 200) {
            return login.issue(exchange, (Accounts.Identity) result.body());
        }
        return result;
    }

    List<Map<String,Object>> summaries() throws IOException {
        var result = new ArrayList<>(index.runs());
        result.addAll(direct.runs());
        result.addAll(integrations.access.book.summaries());
        if (!result.isEmpty()) labelAgents(result);
        return result;
    }

    // Resolve each immutable version, including renamed and deleted agents. Never expose its configuration.
    private void labelAgents(List<Map<String,Object>> rows) {
        var names = registry.agentNames();
        for (var row : rows) {
            if (row.get("agentId") instanceof String id && row.get("agentVersion") instanceof Integer version) {
                String name = names.get(new Registry.AgentVersion(id, version));
                if (name != null) row.put("agentName", name);
            }
        }
    }

    private Map<String,Object> run(String session, String id) throws IOException {
        var record = direct.detail(session, id);
        if (record == null) record = index.detail(session, id);
        return record != null ? record : integrations.access.book.detail(session, id);
    }

    private Demo.Reply get(String route, Accounts.Identity user) throws IOException {
        if (PlatformApi.accepts(route)) return ok(new PlatformApi(this, user).read(route));
        if (route.equals("/users") || route.equals("/roles")) {
            ConsolePermissions.require(user, route.substring(1) + ".view");
            return people(user, route, null);
        }
        if (route.equals("/engines")) {
            ConsolePermissions.require(user, "engines.view");
            return ok(new ConfigImpact(this,user).describe(route, Map.of("items", registry.engines.list())));
        }
        if (route.equals("/access")) {
            ConsolePermissions.require(user, "applications.view", "bindings.view");
            return ok(integrations.visible(user));
        }
        if (route.isEmpty()) {
            var snapshot = registry.snapshot();
            List<Map<String,Object>> runs = user.allows("overview.view") || user.allows("tasks.view")
                    || user.allows("sessions.view") ? summaries() : List.of();
            var view = ConsolePermissions.snapshot(user, registry, snapshot, execution, runs);
            view.put("localDebug", localDebug && user.allows("*"));
            return ok(view);
        }
        var keys = route.split("/", -1);
        if (keys.length == 3 && Set.of("agents","environments").contains(keys[1])) {
            ConsolePermissions.require(user, keys[1] + ".view");
            var versions = registry.versions(keys[1], keys[2]);
            if (!versions.isEmpty()) return ok(Map.of("versions", versions));
        }
        if (keys.length == 4 && "runs".equals(keys[1])) {
            ConsolePermissions.require(user, "tasks.view", "sessions.view");
            var item = run(keys[2], keys[3]);
            if (item != null) {
                if (user.allows("tasks.view")) labelAgents(List.of(item));
                else {
                    item = new LinkedHashMap<>(item);
                    item.keySet().retainAll(Set.of("caseId", "id", "sessionId", "artifactId", "version", "output", "status",
                            "node", "agentId", "action", "appId", "projectId", "sourceId", "requirementId"));
                }
                return ok(item);
            }
        }
        return missing();
    }

    private Demo.Reply people(Accounts.Identity user, String path, JsonNode body) throws IOException {
        return ok(login.accounts.people(user, path, body, ConsolePermissions.MODULES, ConsolePermissions.VALID));
    }

    private Demo.Reply post(String path, JsonNode body, Accounts.Identity user) throws IOException {
        if (Set.of("/users", "/users/delete", "/roles", "/roles/delete").contains(path)) return people(user, path, body);
        if (path.equals("/policy")) {
            synchronized (registry) {
                var next = ResourcePolicy.parse(body);
                var old = registry.snapshot().policy();
                ConsolePermissions.policy(user, old, next);
                return ok(registry.publish(next));
            }
        }
        if (path.equals("/access")) {
            integrations.publish(body, user);
            return ok(integrations.visible(user));
        }
        if (path.equals("/access/test")) return ok(integrations.preview(body));
        if (path.equals("/cancel") && body.size() == 2) {
            String session = text(body, "caseId"), id = text(body, "id");
            var result = direct.cancel(session, id);
            if (result == null) result = index.cancel(session, id);
            if (result != null) return result;
            var child = integrations.access.book.cancel(session, id);
            return child != null ? new Demo.Reply(202, child) : missing();
        }
        if (path.equals("/runs")) {
            if (!localDebug) throw new SecurityException();
            boolean resume = body.has("sessionId");
            if (body.size() != (resume ? 7 : 6)) return invalid();
            return direct.start(new Invocations.Request(text(body,"instanceId"), text(body,"agentId"), number(body,"agentVersion"),
                    number(body,"environmentVersion"), text(body,"instruction"), text(body,"requestId"),
                    resume ? text(body,"sessionId") : null));
        }
        if (path.equals("/agents/delete") && body.size() == 2) {
            String id = text(body, "id");
            synchronized (integrations) {
                if (integrations.applications().stream().flatMap(a -> a.routes().stream()).anyMatch(r -> r.agentId().equals(id))
                        || busy("agentId", id)) throw new Registry.Conflict("请先移除节点绑定并等待任务结束");
                return ok(registry.removeAgent(id, number(body, "version"), user.username()));
            }
        }
        if (path.equals("/engines") || path.equals("/engines/delete")) {
            String id = text(body, "id");
            boolean delete = path.endsWith("/delete");
            boolean busy = delete && busy("engineId", id);
            synchronized (registry) {
                boolean used = busy || registry.current().agents().stream().anyMatch(a -> id.equals(a.engine()));
                return ok(registry.engines.publish(body, delete, used));
            }
        }
        if (path.equals("/agents") && body.path("enabled").isBoolean()) {
            int size = 5 + (body.has("environment") ? 1 : 0) + (body.has("engine") ? 1 : 0) + (body.has("model") ? 1 : 0) + (body.has("skills") ? 1 : 0) + (body.has("mcpTools") ? 1 : 0);
            if (body.size() != size) return invalid();
            List<Capabilities.Skill> skills = null;
            if (body.has("skills")) {
                if (!body.get("skills").isArray()) return invalid();
                skills = new ArrayList<>();
                for (var ref : body.get("skills")) {
                    if (!ref.isObject() || ref.size() != (ref.has("sha256") ? 3 : 2)) return invalid();
                    skills.add(new Capabilities.Skill(text(ref, "id"), text(ref, "version"),
                            ref.has("sha256") ? text(ref, "sha256") : null));
                }
            }
            List<String> tools = null;
            if (body.has("mcpTools")) {
                if (!body.get("mcpTools").isArray()) return invalid();
                tools = new ArrayList<>();
                for (var tool : body.get("mcpTools")) {
                    if (!tool.isTextual()) return invalid();
                    tools.add(tool.textValue());
                }
            }
            synchronized (integrations) {
                String id = text(body, "id");
                String engine = body.has("engine") ? text(body, "engine") : null;
                boolean enabled = body.get("enabled").booleanValue();
                new BindingChecks(this, user).agent(id, engine, enabled);
                return ok(registry.publish(id, number(body,"version"), text(body,"name"),
                        text(body,"prompt"), body.has("environment") ? text(body,"environment") : null, enabled,
                        body.has("model") ? text(body, "model") : null, skills, tools, user.username(), engine));
            }
        }
        if (path.equals("/environments") && body.size() == 4)
            return ok(registry.publish(text(body,"id"), number(body,"version"), text(body,"name"),
                    number(body,"timeoutSeconds")));
        return invalid();
    }

    boolean busy(String field, String id) throws IOException {
        return summaries().stream().anyMatch(r -> id.equals(r.get(field))
                && Set.of("queued","running","cancelling","cleanup_pending").contains(r.get("status")));
    }

    private static String text(JsonNode body, String key) {
        String value = body.path(key).textValue();
        if (value == null || !StandardCharsets.UTF_8.newEncoder().canEncode(value)) throw new IllegalArgumentException();
        return value;
    }

    private static int number(JsonNode body, String key) {
        if (!body.path(key).isInt()) throw new IllegalArgumentException();
        return body.get(key).intValue();
    }

    private static Demo.Reply ok(Object body) { return new Demo.Reply(200, body); }
    private static Demo.Reply invalid() { return new Demo.Reply(400, Map.of("error", "请检查参数、环境和版本")); }
    private static Demo.Reply missing() { return new Demo.Reply(404, Map.of("error", "找不到该记录")); }
}
