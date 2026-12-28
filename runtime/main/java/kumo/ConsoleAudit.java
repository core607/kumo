package kumo;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.util.*;

/** Project only audited fields. Never serialize a raw request or authentication response into the log. */
final class ConsoleAudit {
    @FunctionalInterface interface Operation { Demo.Reply run() throws IOException; }
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Map<String, String> MODULES = Map.ofEntries(
            Map.entry("/auth/login","登录认证"), Map.entry("/auth/logout","登录认证"),
            Map.entry("/auth/password","登录认证"), Map.entry("/users","用户管理"),
            Map.entry("/users/delete","用户管理"), Map.entry("/roles","角色管理"),
            Map.entry("/roles/delete","角色管理"), Map.entry("/agents","Agent 管理"),
            Map.entry("/agents/delete","Agent 管理"), Map.entry("/environments","执行环境"),
            Map.entry("/engines","执行引擎"), Map.entry("/engines/delete","执行引擎"),
            Map.entry("/systems","接入系统"), Map.entry("/bindings","节点绑定"),
            Map.entry("/clusters","集群管理"), Map.entry("/clusters/delete","集群管理"),
            Map.entry("/execution-environments","执行环境"), Map.entry("/execution-environments/delete","执行环境"),
            Map.entry("/models","模型服务"), Map.entry("/mcp","MCP 管理"), Map.entry("/skills","Skill 管理"),
            Map.entry("/access","业务接入"), Map.entry("/policy","平台配置"), Map.entry("/cancel","任务管理"));
    private final AuditLog sink;
    private final String path;
    private final String actor;
    private final String subject;
    private final JsonNode old;
    private final SystemCatalog systems;

    ConsoleAudit(ConsoleApi api, Accounts.Identity identity, String path, JsonNode body) {
        this.sink = api.audit();
        this.path = path;
        systems = path.startsWith("/execution-environments") ? api.registry().workers.systems : null;
        var accounts = api.login().accounts;
        String user = body.path("username").asText("");
        actor = path.equals("/auth/login") ? accounts.known(user) ? user : "未知账号"
                : identity == null ? "未登录" : identity.username();
        subject = path.startsWith("/auth/") ? actor : path.startsWith("/users") ? user : body.path("id").asText("");
        Object prior = switch (path) {
            case "/agents", "/agents/delete", "/environments" -> {
                String kind = path.startsWith("/agents") ? "agents" : "environments";
                var versions = api.registry().versions(kind, subject);
                yield versions.isEmpty() ? null : versions.getLast();
            }
            case "/users", "/users/delete", "/roles", "/roles/delete" -> accounts.auditValue(path, subject);
            case "/engines", "/engines/delete" -> api.registry().engines.list().stream().filter(e -> e.id().equals(subject)).findFirst().orElse(null);
            case "/models" -> api.registry().workers.models.view().items().stream()
                    .filter(m -> m.id().equals(subject)).findFirst().orElse(null);
            case "/execution-environments", "/execution-environments/delete" -> api.registry().workers.environments.list()
                    .stream().filter(e -> e.id().equals(subject)).findFirst().orElse(null);
            case "/clusters", "/clusters/delete" -> api.registry().workers.clusters.list()
                    .stream().filter(c -> c.id().equals(subject)).findFirst().orElse(null);
            case "/mcp" -> api.registry().workers.mcp.view().items().stream()
                    .filter(m -> m.id().equals(subject)).findFirst().orElse(null);
            case "/access" -> api.integrations().config();
            case "/policy" -> api.registry().snapshot().policy();
            default -> null;
        };
        old = JSON.valueToTree(prior);
    }

    private static Map<String,String> fields(JsonNode item) {
        var result = new LinkedHashMap<String,String>();
        for (String key : List.of("version", "enabled", "role", "model", "environment", "timeoutSeconds", "engine",
                "capacity", "cpuMillis", "memoryMiB", "contextLength", "thinking", "maxOutputTokens", "hasKey",
                "defaultModel", "concurrency", "skills", "mcpTools", "applications", "permissions",
                "disabledSkills", "disabledModels", "disabledTools")) {
            var field = item.path(key);
            if (field.isArray()) result.put(key, Integer.toString(field.size()));
            else if (field.isValueNode() && !field.isNull()) result.put(key, field.asText());
        }
        if (item.has("applications")) {
            int count = 0;
            for (var app : item.get("applications")) count += app.path("routes").size();
            result.put("bindings", Integer.toString(count));
        }
        return result;
    }

    private void quotas(JsonNode next, Map<String,String> before, Map<String,String> after) {
        var prior = old.path("allocations");
        var current = next.path("allocations");
        var ids = new TreeSet<String>();
        prior.propertyStream().forEach(entry -> ids.add(entry.getKey()));
        current.propertyStream().forEach(entry -> ids.add(entry.getKey()));
        for (var id : ids) {
            int from = prior.path(id).asInt(0), to = current.path(id).asInt(0);
            if (from == to) continue;
            String key = "allocation:" + systems.auditName(id);
            before.put(key, Integer.toString(from));
            after.put(key, Integer.toString(to));
        }
    }

    private String action(JsonNode body) {
        if (PlatformApi.accepts(path)) {
            switch (body.path("action").asText()) {
                case "delete": return "删除";
                case "create": return "新增";
                case "rotate": return "轮换密钥";
                case "revoke": return "吊销密钥";
                case "default": return "设为默认";
                case "activateDefault": return "启用并设为默认";
                case "pauseDefault": return "暂停默认模型";
                case "disable": return "停用";
                case "enable": return "启用";
            }
            if (path.endsWith("/delete")) return "删除";
        }
        return switch (path) {
            case "/auth/login" -> "登录";
            case "/auth/logout" -> "退出";
            case "/auth/password" -> "修改密码";
            case "/cancel" -> "取消";
            case "/users/delete", "/roles/delete", "/agents/delete", "/engines/delete" -> "删除";
            case "/access", "/policy" -> "修改";
            default -> {
                if (body.path("version").asInt(-1) == 0) yield "新增";
                if (path.equals("/users") && body.has("password")) yield "重置密码";
                if (old.has("enabled") && body.has("enabled") && !old.get("enabled").equals(body.get("enabled")))
                    yield body.path("enabled").asBoolean() ? "启用" : "停用";
                yield "修改";
            }
        };
    }

    Demo.Reply record(JsonNode body, Operation operation) throws IOException {
        if (!MODULES.containsKey(path)) return operation.run();
        Demo.Reply result;
        try {
            result = operation.run();
        } catch (SecurityException denied) {
            result = new Demo.Reply(403, Map.of("error", "没有此操作的权限"));
        } catch (Registry.Conflict conflict) {
            result = new Demo.Reply(409, Map.of("error", conflict.getMessage()));
        } catch (Access.Denied denied) {
            result = new Demo.Reply(denied.status, Map.of("error", denied.getMessage()));
        } catch (IllegalArgumentException invalid) {
            result = new Demo.Reply(400, Map.of("error", "请检查参数、环境和版本"));
        } catch (IOException failure) {
            result = new Demo.Reply(500, Map.of("error", "保存失败"));
        }
        boolean success = result.status() < 300;
        String target = subject;
        var before = new LinkedHashMap<String,String>();
        var after = new LinkedHashMap<String,String>();
        if (success) {
            var value = JSON.valueToTree(result.body());
            if (path.equals("/systems")) value = value.path("system");
            if (path.equals("/bindings")) target = body.path("appId").asText() + "/" +
                    body.path("projectId").asText() + "/" + body.path("node").asText();
            if (target.isBlank()) target = value.path("id").asText(MODULES.get(path));
            if (value.has("items") && PlatformApi.accepts(path)) {
                var refs = value.path("items");
                for (var ref : refs) if (target.equals(ref.path("id").asText())) value = ref;
                if (body.path("id").asText().isEmpty() && !refs.isEmpty()) {
                    value = refs.get(refs.size()-1);
                    target = value.path("id").asText(MODULES.get(path));
                }
            }
            if (!path.startsWith("/auth/") && !path.equals("/cancel")) {
                before.putAll(fields(old));
                if (systems != null) quotas(value, before, after);
                if (!path.endsWith("/delete") && !"delete".equals(body.path("action").asText())) after.putAll(fields(value));
                if (List.of("apiKey", "token", "kubeconfig").stream().anyMatch(k -> !body.path(k).asText().isBlank())
                        || path.equals("/systems") && Set.of("rotate", "revoke").contains(body.path("action").asText()))
                    after.put("credentialChanged", "true");
                if (value.has("prompt") && !old.path("prompt").equals(value.path("prompt")))
                    after.put("promptChanged", "true");
            }
            if (path.equals("/auth/password") || path.equals("/users") && body.has("password"))
                after.put("passwordChanged", "true");
        } else if (old.isNull() && !path.startsWith("/auth/")) {
            target = MODULES.get(path);
        }
        try {
            sink.append(actor, MODULES.get(path), action(body), target, result.status(), before, after);
        } catch (IOException failure) {
            System.err.println("Could not persist management audit event");
            if (success) return new Demo.Reply(500, Map.of("error", "操作已生效，但审计记录写入失败，请检查存储"));
        }
        return result;
    }
}
