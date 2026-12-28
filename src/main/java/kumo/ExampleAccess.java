package kumo;

import java.util.*;
import static kumo.Access.*;

/** The public order example is an in-process client. It never accepts a remote credential. */
final class ExampleAccess implements Integrations.Host {
    static final String PROJECT = "shopdemo";
    private final Registry registry;
    private Integrations directory;

    ExampleAccess(Registry registry) { this.registry = registry; }
    void connect(Integrations value) { directory = value; }

    public App initial() {
        return new App("sample", "", true, registry.concurrency, List.of(
                new Route(PROJECT, "analysis", "analyst", null, false),
                new Route(PROJECT, "design", "designer", "analysis", false)), null);
    }

    public Route binding(App app, String project, String node, String agent, String env, Route old) {
        if (!app.id().equals("sample")) return Integrations.Host.super.binding(app, project, node, agent, env, old);
        require(PROJECT.equals(project) && Set.of("analysis", "design").contains(node));
        return new Route(project, node, agent, node.equals("design") ? "analysis" : null, false, true, env);
    }

    public void validateRoute(Route route) {
        require(PROJECT.equals(route.projectId()) && !route.allowMaterial());
        require(route.node().equals("analysis") && route.source() == null
                || route.node().equals("design") && "analysis".equals(route.source()));
    }

    public List<Target> resolve(App app, Request request) {
        throw new Denied(403, "请使用独立接入系统");
    }

    Registry.Binding bind(Attempt input) {
        var app = directory.hostApp();
        if (!app.enabled()) throw new Registry.Conflict("示例接入已停用");
        try {
            var route = app.route(PROJECT, input.action().equals("design") ? "design" : "analysis");
            var value = registry.bind(route.agentId(), app.id(), route.environmentId());
            if (!route.allowCapabilities() && (!value.pin().skills().isEmpty() || !value.pin().mcpTools().isEmpty()))
                throw new Registry.Conflict("请先确认节点能力授权");
            return value;
        } catch (Denied unavailable) {
            throw new Registry.Conflict("示例节点未绑定");
        }
    }
}
