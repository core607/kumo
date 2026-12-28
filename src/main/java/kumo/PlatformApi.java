package kumo;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.util.*;
import static kumo.ConsolePermissions.require;
import static kumo.Access.*;

/** Authorization and projections for the platform catalogs. All edits use optimistic versions. */
record PlatformApi(ConsoleApi api, Accounts.Identity user) {
    private static final Map<String,String> PAGES = Map.of(
            "/systems","applications", "/bindings","bindings", "/models","models",
            "/clusters","clusters", "/execution-environments","environments", "/skills","skills", "/mcp","mcp");

    static boolean accepts(String path) {
        int end = path.indexOf('/', 1);
        return PAGES.containsKey(end < 0 ? path : path.substring(0, end));
    }

    private WorkerDispatch workers() { return api.registry().workers; }

    Object read(String path) throws IOException {
        var key = PAGES.get(path);
        if (key == null) throw new IllegalArgumentException();
        if (key.equals("environments") && !user.allows("environments.view")) {
            require(user, "bindings.view");
            return Map.of("environments", workers().environments.list().stream().map(e -> Map.of(
                    "id", e.id(), "name", e.name(), "enabled", e.enabled(), "allocations", e.allocations())).toList());
        }
        require(user, key + ".view");
        var w = workers();
        if (path.equals("/systems") || path.equals("/bindings")) {
            synchronized (api.integrations()) { return system(path, null); }
        }
        Object view = switch (path) {
            case "/models" -> w.models.view(api.registry().snapshot().policy());
            case "/skills" -> w.skills.view();
            case "/mcp" -> w.mcp.view();
            case "/clusters" -> w.clusters.handle(path, null, List.of());
            case "/execution-environments" -> environment(path, null);
            default -> throw new IllegalArgumentException();
        };
        return new ConfigImpact(api, user).describe(path, view);
    }

    private void permission(String path, JsonNode body) {
        if (path.equals("/systems/directory")) { require(user, "bindings.view"); return; }
        if (path.equals("/clusters/contexts")) { require(user, "clusters.create", "clusters.edit", "clusters.test"); return; }
        if (path.equals("/skills/read")) { require(user, "skills.view"); return; }
        var base = path.split("/", -1);
        var module = PAGES.get("/" + base[1]);
        String action = body.path("action").asText();
        if (base.length == 3) {
            if (!Set.of("test","delete").contains(base[2])) throw new IllegalArgumentException();
            require(user, module + "." + base[2]);
            return;
        }
        if (base.length != 2) throw new IllegalArgumentException();
        String operation = switch (path) {
            case "/bindings", "/skills" -> switch (action) {
                case "create","delete" -> action;
                default -> "edit";
            };
            case "/models", "/mcp", "/systems" -> action.equals("delete") ? "delete"
                    : action.equals("save") && body.path("id").asText().isEmpty() ? "create" : "edit";
            default -> body.path("id").asText().isEmpty() ? "create" : "edit";
        };
        require(user, module + "." + operation);
    }

    Object write(String path, JsonNode body) throws IOException {
        permission(path, body);
        var w = workers();
        var id = body.path("id").asText();
        return switch (path) {
            case "/systems", "/bindings" -> {
                var directory = api.integrations();
                synchronized (directory) {
                    synchronized (directory.access.book) {
                        var result = system(path, body);
                        directory.access.book.revoke(directory);
                        yield result;
                    }
                }
            }
            case "/systems/directory", "/systems/test" -> system(path, body);
            case "/clusters", "/clusters/contexts", "/clusters/test", "/clusters/delete" -> {
                var refs = new ArrayList<>(w.environments.list().stream().filter(e -> id.equals(e.clusterId()))
                        .map(ExecutionEnvironments.Spec::name).toList());
                if (path.endsWith("/delete") && (api.busy("clusterId", id) || w.environments.probing(id)))
                    refs.add("未结束任务");
                yield w.clusters.handle(path, body, refs);
            }
            case "/execution-environments" -> {
                synchronized (api.integrations()) {
                    new BindingChecks(api, user).environment(id, body.path("location").asText());
                    yield environment(path, body);
                }
            }
            case "/execution-environments/delete", "/execution-environments/test" -> environment(path, body);
            case "/models/test" -> w.testModel(body);
            case "/skills/read" -> w.skills.read(body);
            case "/skills/test" -> w.skills.test(body);
            case "/mcp/test" -> w.mcp.test(body);
            case "/skills", "/models", "/mcp" -> publish(path, body);
            default -> throw new IllegalArgumentException();
        };
    }

    private Object publish(String path, JsonNode body) throws IOException {
        var w = workers();
        Set<String> refs = new HashSet<>();
        if ("delete".equals(body.path("action").asText())) {
            for (var row : api.summaries()) {
                if (!Set.of("queued","running","cancelling","cleanup_pending").contains(row.get("status"))) continue;
                JsonNode pin = JSON.valueToTree(row);
                if (path.equals("/models")) refs.add(pin.path("model").asText());
                if (path.equals("/skills")) for (var s : pin.path("skills")) refs.add(s.path("id").asText()+"@"+s.path("version").asText());
                if (path.equals("/mcp")) for (var t : pin.path("mcpTools")) refs.add(t.asText());
            }
        }
        synchronized (api.registry()) {
            for (var agent : api.registry().current().agents()) {
                if (path.equals("/models")) refs.add(agent.model());
                if (path.equals("/skills")) for (var s : agent.skills()) refs.add(s.id()+"@"+s.version());
                if (path.equals("/mcp")) refs.addAll(agent.mcpTools());
            }
            var result = switch (path) {
                case "/models" -> w.models.publish(body, refs, api.registry().snapshot().policy());
                case "/skills" -> w.skills.publish(body, refs);
                case "/mcp" -> w.mcp.publish(body, refs);
                default -> throw new IllegalArgumentException();
            };
            w.refresh();
            return result;
        }
    }

    private Object system(String path, JsonNode body) throws IOException {
        var config = api.integrations().config();
        String appId = body == null ? "" : body.path("appId").asText();
        if (body != null && path.equals("/bindings") && !workers().systems.managed(appId))
            return api.integrations().editBinding(body);
        var result = workers().systems.handle(path, body, config.applications(), config.version(),
                (agent, env) -> api.registry().bind(agent, appId, env));
        if (body == null && path.equals("/bindings")) return new BindingChecks(api, user).describe(result);
        return result;
    }

    private Object environment(String path, JsonNode body) throws IOException {
        var systems = new TreeMap<>(workers().systems.names());
        var refs = new ArrayList<String>();
        String id = body == null ? "" : body.path("id").asText();
        for (var app : api.integrations().applications()) {
            systems.putIfAbsent(app.id(), app.id().equals("sample") ? "Demo" : app.id());
            for (var route : app.routes()) if (id.equals(route.environmentId()))
                refs.add(systems.get(app.id()) + " · " + route.projectId() + " · " + route.node());
        }
        if (path.endsWith("/delete") && api.busy("environmentId", id)) refs.add("未结束任务");
        var result = workers().environments.handle(path, body, systems, refs);
        if (body == null && api.integrations().access.book instanceof MysqlRuns shared) return shared.usage(result);
        return result;
    }
}
