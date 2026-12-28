package kumo;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.util.*;

/** Show the effect of a change without granting access to another menu. */
record ConfigImpact(ConsoleApi api, Accounts.Identity viewer) {
    private static final Set<String> BUSY = Set.of("queued","running","cancelling","cleanup_pending");

    private static void add(Map<String,Set<String>> index, String id, String label, boolean visible) {
        if (id != null && !id.isBlank())
            index.computeIfAbsent(id, key -> new LinkedHashSet<>()).add(visible ? label : "存在关联记录");
    }

    private static String service(String tool) {
        int split = tool.indexOf('.');
        return split < 0 ? "" : tool.substring(0, split);
    }

    static List<String> keys(Map<String,Object> run, String path) {
        var keys = new ArrayList<String>();
        switch (path) {
            case "/models" -> keys.add((String)run.get("model"));
            case "/engines" -> keys.add((String)run.get("engineId"));
            case "/clusters" -> keys.add((String)run.get("clusterId"));
            case "/execution-environments" -> keys.add((String)run.get("environmentId"));
            case "/skills" -> {
                if (run.get("skills") instanceof List<?> skills)
                    for (Object obj : skills) if (obj instanceof Capabilities.Skill s) keys.add(s.id()+"@"+s.version());
            }
            case "/mcp" -> {
                if (run.get("mcpTools") instanceof List<?> tools)
                    for (Object tool : tools) keys.add(service((String)tool));
            }
            default -> throw new IllegalArgumentException();
        }
        return keys;
    }

    Object describe(String path, Object payload) throws IOException {
        var w = api.registry().workers;
        var refs = new TreeMap<String,Set<String>>();
        var active = new TreeMap<String,Set<String>>();
        var affected = new TreeMap<String,Map<String,Set<String>>>();
        if (path.equals("/clusters")) {
            for (var env : w.environments.list())
                add(refs, env.clusterId(), env.name(), viewer.allows("environments.view"));
        } else if (path.equals("/execution-environments")) {
            var names = w.systems.names();
            for (var app : api.integrations().applications()) {
                for (var route : app.routes()) {
                    String node = w.systems.nodeLabel(app.id(), route);
                    String owner = names.getOrDefault(app.id(), app.id().equals("sample") ? "Demo" : app.id());
                    add(refs, route.environmentId(), owner + " · " + node, viewer.allows("bindings.view"));
                    add(affected.computeIfAbsent(route.environmentId(), k -> new TreeMap<>()),
                            app.id(), node, viewer.allows("bindings.view"));
                }
            }
        } else {
            var primary = api.registry().snapshot().policy().defaultModel();
            boolean visible = viewer.allows("agents.view");
            for (var agent : api.registry().current().agents()) {
                switch (path) {
                    case "/models" -> add(refs, agent.model().isEmpty() ? primary : agent.model(), agent.name(), visible);
                    case "/engines" -> add(refs, agent.engine(), agent.name(), visible);
                    case "/skills" -> agent.skills().forEach(s -> add(refs, s.id()+"@"+s.version(), agent.name(), visible));
                    case "/mcp" -> agent.mcpTools().forEach(t -> add(refs, service(t), agent.name(), visible));
                    default -> throw new IllegalArgumentException();
                }
            }
        }
        for (var row : api.summaries()) {
            if (!BUSY.contains(row.get("status"))) continue;
            String label = (String) row.getOrDefault("businessTitle", row.getOrDefault("requirementId", "任务"));
            label += " · " + row.get("id").toString().substring(0, Math.min(8, row.get("id").toString().length()));
            for (var key : keys(row, path)) add(active, key, label, viewer.allows("tasks.view"));
        }
        ObjectNode result = Access.JSON.valueToTree(payload);
        if (path.equals("/execution-environments")) result.set("allocationNodes", Access.JSON.valueToTree(affected));
        result.set("references", Access.JSON.valueToTree(refs));
        result.set("active", Access.JSON.valueToTree(active));
        if (path.equals("/models") && viewer.allows("agents.view")) {
            var followers = api.registry().current().agents().stream()
                    .filter(a -> a.model().isEmpty()).map(Registry.Agent::name).toList();
            result.set("defaultAgents", Access.JSON.valueToTree(followers));
        }
        return result;
    }
}
