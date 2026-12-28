package kumo;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.*;
import static kumo.Access.*;

/** Binding edits, Agent publications and environment changes all use the integrations monitor. */
record BindingChecks(ConsoleApi api, Accounts.Identity viewer) {
    void agent(String id, String engine, boolean enabled) {
        if (id.isEmpty() || api.registry().workers == null) return;
        var current = api.registry().current().agents().stream().filter(a -> a.id().equals(id)).findFirst();
        if (current.isEmpty()) return;
        var prior = current.get().engine();
        if (!enabled && (engine == null || prior.equals(engine))) return;
        var next = api.registry().engines.resolve(engine == null ? prior : engine);
        var locations = new HashMap<String,String>();
        for (var e : api.registry().workers.environments.list()) locations.put(e.id(), e.location());
        check(route -> id.equals(route.agentId()) && locations.containsKey(route.environmentId())
                ? next.placementProblem("kubernetes".equals(locations.get(route.environmentId()))) : "");
    }

    void environment(String id, String location) {
        if (id.isEmpty() || api.registry().workers.environments.list().stream()
                .noneMatch(e -> id.equals(e.id()) && !location.equals(e.location()))) return;
        var engines = new HashMap<String,EngineCatalog.Engine>();
        for (var e : api.registry().engines.list()) engines.put(e.id(), e);
        var agents = new HashMap<String,EngineCatalog.Engine>();
        for (var a : api.registry().current().agents()) agents.put(a.id(), engines.get(a.engine()));
        check(route -> id.equals(route.environmentId()) && agents.get(route.agentId()) != null
                ? agents.get(route.agentId()).placementProblem(location.equals("kubernetes")) : "");
    }

    private void check(java.util.function.Function<Route,String> problem) {
        var catalog = api.registry().workers.systems;
        var names = catalog.names();
        var conflicts = new ArrayList<String>();
        String reason = "";
        for (var app : api.integrations().applications()) {
            for (var route : app.routes()) {
                String message = problem.apply(route);
                if (message.isEmpty()) continue;
                if (!viewer.allows("bindings.view")) throw new Registry.Conflict(message + "，请联系管理员调整已有节点绑定");
                reason = message;
                var name = names.getOrDefault(app.id(), app.id().equals("sample") ? "Demo" : app.id());
                conflicts.add(name + " · " + catalog.nodeLabel(app.id(), route));
            }
        }
        if (!conflicts.isEmpty()) throw new Registry.Conflict(reason + "。请先调整节点绑定「"
                + String.join("」、「", conflicts.subList(0, Math.min(3, conflicts.size()))) + "」"
                + (conflicts.size() > 3 ? "等 " + conflicts.size() + " 处" : ""));
    }

    Object describe(Object payload) {
        ObjectNode view = JSON.valueToTree(payload);
        var apps = new HashMap<String,App>();
        for (var app : api.integrations().applications()) apps.put(app.id(), app);
        for (var row : view.path("bindings")) {
            var app = apps.get(row.path("appId").asText());
            var route = app.route(row.path("projectId").asText(), row.path("node").asText());
            var problem = api.integrations().bindingProblem(app, route);
            if (!problem.isEmpty()) ((ObjectNode) row).put("unavailable", problem);
        }
        return view;
    }
}
