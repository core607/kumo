package kumo;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.*;
import java.util.stream.Collectors;
import static kumo.Accounts.Identity;

/** Only listed operations can be assigned to a custom role. */
final class ConsolePermissions {
    private record Action(String id, String name) {}
    private record Module(String id, String name, List<Action> actions) {}
    private static final Map<String, String> LABELS = Map.of("view","查看","create","新增","edit","编辑",
            "delete","删除","cancel","取消任务","test","测试连接","run","本地试运行");
    private static Module module(String id, String name, String... verbs) {
        return new Module(id, name, Arrays.stream(verbs).map(v -> new Action(v, LABELS.get(v))).toList());
    }
    static final List<Module> MODULES = List.of(
            module("overview", "运行概览", "view"),
            module("agents", "Agent 管理", "view", "create", "edit", "delete"),
            module("engines", "执行引擎", "view", "create", "edit", "delete"),
            module("applications", "接入系统", "view", "create", "edit", "test"),
            module("bindings", "节点绑定", "view", "create", "edit", "delete"),
            module("sessions", "会话管理", "view"),
            module("tasks", "任务管理", "view", "cancel"),
            module("models", "模型服务", "view", "create", "edit", "test", "delete"),
            module("clusters", "集群管理", "view", "create", "edit", "test", "delete"),
            module("environments", "执行环境", "view", "create", "edit", "test", "delete"),
            module("skills", "Skill 管理", "view", "create", "edit", "test", "delete"),
            module("mcp", "MCP 管理", "view", "create", "edit", "test", "delete"),
            module("audit", "操作审计", "view"),
            module("users", "用户管理", "view", "create", "edit", "delete"),
            module("roles", "角色管理", "view", "create", "edit", "delete"));
    static final Set<String> VALID = MODULES.stream().flatMap(m -> m.actions.stream().map(a -> m.id + "." + a.id))
            .collect(Collectors.toUnmodifiableSet());

    static void require(Identity user, String... permissions) {
        if (Arrays.stream(permissions).noneMatch(user::allows)) throw new SecurityException();
    }

    static void policy(Identity user, ResourcePolicy old, ResourcePolicy next) {
        if (old.concurrency() != next.concurrency()) require(user, "*");
        if (!old.defaultModel().equals(next.defaultModel()) || !old.disabledModels().equals(next.disabledModels()))
            require(user, "models.edit");
        if (!old.disabledSkills().equals(next.disabledSkills()) || !old.disabledTools().equals(next.disabledTools()))
            require(user, "integrations.edit");
        require(user, "models.edit", "integrations.edit");
    }

    // The existing API writes a whole document. Authorize the actual diff, never a client-supplied action.
    static void access(Identity user, Integrations.Config old, Integrations.Config next) {
        if (user.allows("*")) return;
        require(user, "applications.edit", "applications.create", "bindings.edit", "bindings.create", "bindings.delete");
        for (var app : next.applications()) {
            var prior = old.applications().stream().filter(a -> a.id().equals(app.id())).findFirst().orElse(null);
            if (prior == null) {
                require(user, "applications.create");
                if (!app.routes().isEmpty()) require(user, "bindings.create");
                continue;
            }
            if (!Objects.equals(app.lookup(), prior.lookup()) || app.enabled() != prior.enabled()
                    || app.quota() != prior.quota() || !Objects.equals(app.credential(), prior.credential()))
                require(user, "applications.edit");
            for (var r : app.routes()) {
                var found = prior.routes().stream().filter(p -> p.projectId().equals(r.projectId())
                        && p.node().equals(r.node())).findFirst();
                if (found.isEmpty()) require(user, "bindings.create");
                else if (!r.equals(found.get())) require(user, "bindings.edit");
            }
            for (var r : prior.routes()) {
                if (app.routes().stream().noneMatch(p -> r.projectId().equals(p.projectId()) && r.node().equals(p.node())))
                    require(user, "bindings.delete");
            }
        }
    }

    static void write(Identity user, String route, JsonNode body) {
        switch (route) {
            case "/agents", "/engines", "/environments", "/users", "/roles" ->
                require(user, route.substring(1) + (body.path("version").asInt(-1) == 0 ? ".create" : ".edit"));
            case "/agents/delete" -> require(user, "agents.delete");
            case "/engines/delete" -> require(user, "engines.delete");
            case "/users/delete" -> require(user, "users.delete");
            case "/roles/delete" -> require(user, "roles.delete");
            case "/cancel" -> require(user, "tasks.cancel");
            case "/access/test" -> require(user, "applications.test");
            case "/runs" -> require(user, "*");
            case "/access" -> require(user, "applications.edit", "applications.create", "bindings.edit",
                    "bindings.create", "bindings.delete");
            case "/policy" -> require(user, "models.edit", "integrations.edit");
            default -> throw new IllegalArgumentException();
        }
    }

    static Map<String,Object> snapshot(Identity user, Registry registry, Registry.Snapshot state,
                                       Execution execution, List<Map<String,Object>> runs) {
        var catalog = state.catalog();
        var response = new LinkedHashMap<String,Object>();
        if (user.allows("agents.view")) response.put("engines", registry.engines.list().stream().map(e ->
                Map.of("id",e.id(),"name",e.name(),"enabled",e.enabled(),"builtin",e.builtin())).toList());
        if (registry.workers != null && user.allows("agents.view")) {
            var labels = new LinkedHashMap<String,String>();
            for (var model : registry.workers.models.view().items()) labels.put(model.id(), model.name());
            response.put("modelNames", labels);
            var names = new LinkedHashMap<String,String>();
            for (var service : registry.workers.mcp.view().items())
                for (var tool : service.allowed()) names.put(service.id() + "." + tool, service.name() + " · " + tool);
            response.put("toolNames", names);
        }
        boolean configure = user.allows("agents.edit") || user.allows("agents.create");
        if (user.allows("agents.view")) response.put("agents", catalog.agents());
        else if (user.allows("bindings.view") || user.allows("tasks.view") || user.allows("sessions.view")
                || user.allows("overview.view")) {
            response.put("agents", catalog.agents().stream().map(a -> Map.of("id", a.id(), "name", a.name(),
                    "version", a.version(), "enabled", a.enabled())).toList());
        } else response.put("agents", List.of());
        response.put("environments", user.allows("environments.view") || configure ? catalog.environments() : List.of());
        if (!user.allows("tasks.view") && !user.allows("sessions.view")) {
            var summary = Set.of("id", "caseId", "appId", "projectId", "agentId", "agentVersion", "role", "node",
                    "action", "agentName", "businessTitle", "businessCode", "requirementId", "createdAt", "startedAt", "finishedAt", "usage", "status");
            runs = runs.stream().map(row -> {
                Map<String,Object> copy = new LinkedHashMap<>(row);
                copy.keySet().retainAll(summary);
                return copy;
            }).toList();
        }
        response.put("runs", runs);
        if (configure || user.allows("models.view") || user.allows("integrations.view")) {
            var capabilities = registry.capabilities.view;
            boolean models = configure || user.allows("models.view");
            boolean tools = configure || user.allows("integrations.view");
            var policy = state.policy();
            response.put("policy", new ResourcePolicy(policy.version(), policy.concurrency(),
                    models ? policy.defaultModel() : "", tools ? policy.disabledSkills() : List.of(),
                    tools ? policy.disabledTools() : List.of(), models ? policy.disabledModels() : List.of()));
            response.put("model", models ? registry.model : "");
            response.put("capabilities", new Capabilities.View(models ? capabilities.models() : List.of(),
                    tools ? capabilities.skills() : List.of(), tools ? capabilities.mcpTools() : List.of()));
        }
        response.put("provider", registry.workers == null ? execution.provider() : registry.workers.provider());
        response.put("location", execution.location());
        response.put("instanceId", state.instanceId());
        response.put("maxTimeoutSeconds", registry.maxTimeoutSeconds);
        response.put("concurrency", registry.concurrency);
        return response;
    }
}
