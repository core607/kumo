package kumo;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import static kumo.Access.*;
import static kumo.RunBook.*;

/** Installation-owned application grants. A credential is always a deployment reference. */
final class Integrations implements Directory, Runner {
    record Config(int version, List<App> applications) {}

    interface Host {
        App initial();
        void validateRoute(Route route);
        default Route binding(App app, String project, String node, String agent, String env, Route old) {
            if (old == null) throw new Registry.Conflict("未找到可用业务目录");
            return new Route(project, node, agent, old.source(), old.allowMaterial(), old.allowCapabilities(), env);
        }
        List<Target> resolve(App app, Request request);
    }

    private final Host host;
    private final Registry registry;
    private final Execution execution;
    private final Path file;
    private volatile Config current;
    final Access access;
    private final SystemCatalog systems;

    Integrations(Path data, Registry registry, Execution execution, Host host) throws IOException {
        this(data, registry, execution, host, null);
    }

    Integrations(Path data, Registry registry, Execution execution, Host host, MysqlRuntime shared) throws IOException {
        this.host = host;
        this.registry = registry;
        this.systems = registry.workers == null ? null : registry.workers.systems;
        this.execution = execution;
        file = data.resolve("applications.json");
        reload();
        MysqlCatalog.onRefresh(data, this::reload);
        access = new Access(this, shared == null ? new RunBook(data, this) : shared.runs(this));
    }

    private synchronized void reload() throws IOException {
        var loaded = MysqlCatalog.exists(file) ? MysqlCatalog.read(file, Config.class) : new Config(0, List.of());
        if (loaded.applications.stream().noneMatch(a -> a.id().equals(host.initial().id()))) {
            var withHost = new ArrayList<>(loaded.applications);
            withHost.add(host.initial());
            loaded = new Config(loaded.version, List.copyOf(withHost));
        }
        current = loaded;
    }

    Config config() { return current; }
    public List<App> applications() {
        if (systems == null) return current.applications;
        var all = new ArrayList<>(current.applications);
        all.addAll(systems.applications());
        return List.copyOf(all);
    }
    public String appName(String id) { return systems == null ? null : systems.names().get(id); }
    public App managed(String auth) { return systems == null ? null : systems.authorize(auth); }
    public SystemCatalog.Binding label(String app, String project, String node) {
        return systems == null ? null : systems.binding(app, project, node);
    }
    public void recover(Pin pin, String id, String attemptId) throws IOException {
        if (registry.workers != null) registry.workers.recover(pin.target(), id, attemptId);
        else recover(id, attemptId);
    }
    public String provider() { return execution.provider(); }
    public String location() { return execution.location(); }

    public void recover(String id, String attemptId) throws IOException {
        if (!(execution.transport() instanceof JobTransport jobs)) throw new IOException("Restore original deployment");
        try { jobs.recover(id, attemptId); }
        catch (InterruptedException ex) { Thread.currentThread().interrupt(); throw new IOException(ex); }
    }

    App hostApp() {
        return applications().stream().filter(a -> a.id().equals(host.initial().id())).findFirst().orElseThrow();
    }

    public List<Target> resolve(App app, Request request) {
        if (systems != null && systems.managed(app.id())) return systems.resolve(app, request);
        return app.id().equals(host.initial().id()) ? host.resolve(app, request) : Directory.super.resolve(app, request);
    }

    public Pin bind(String id) { return bind(id, null, null); }

    private String quotaOwner(App app, Route route) {
        return access.book instanceof MysqlRuns || !SystemCatalog.generation(app).isEmpty() || app.id().equals(host.initial().id())
                || !"default".equals(route.environmentId()) ? app.id() : null;
    }

    public Pin bind(App app, Route route) {
        return bind(route.agentId(), quotaOwner(app, route), route.environmentId());
    }

    String bindingProblem(App app, Route route) {
        if (!app.enabled()) return "系统已停用或凭证已失效";
        try {
            var pin = registry.bind(route.agentId(), quotaOwner(app, route), route.environmentId()).pin();
            if (!route.allowCapabilities() && (!pin.skills().isEmpty() || !pin.mcpTools().isEmpty()))
                return "节点未授权 Skill 或 MCP";
            return "";
        } catch (Registry.Conflict conflict) {
            return conflict.getMessage();
        } catch (IllegalArgumentException invalid) {
            return "执行引擎与环境不兼容";
        }
    }

    private Pin bind(String id, String app, String environment) {
        try {
            var binding = registry.bind(id, app, environment);
            var p = binding.pin();
            return new Pin(p.agentId(), p.agentVersion(), p.environmentId(), p.environmentVersion(),
                    p.timeoutSeconds(), p.model(), binding.prompt(), p.skills(), p.mcpTools(), binding.skillText(), p.target());
        } catch (Registry.Conflict disabled) {
            throw new Denied(403, "Agent 或执行环境不可用");
        }
    }

    void recover(MysqlRuns.Embedded work) throws IOException {
        registry.workers.recover(work.target(), work.input().runId(), work.input().attemptId());
    }

    Result run(MysqlRuns.Embedded work, Progress progress) {
        try {
            if (!progress.admitted()) return Result.from(Execution.Outcome.cancelled());
            var base = work.editable() && execution.provider().equals("offline") ? Execution.offline(true) : execution;
            var worker = registry.workers.prepare(work.target(), base, work.input().mcpTools());
            return Result.from(worker.run(work.bound(), progress::stage, progress::pid));
        } catch (IOException | IllegalArgumentException | Registry.Conflict unavailable) {
            return Result.from(new Execution.Outcome(0, "failed", Execution.Diagnostic.failure("environment_unavailable")));
        }
    }

    public Result run(Work work, Progress progress) {
        var pin = work.pin();
        var turns = work.history().stream().map(t -> new Attempt.Turn(t.instruction(), t.output())).toList();
        var attempt = new Attempt(1, work.runId(), work.attemptId(), pin.agentId(), "invoke", 0,
                work.instruction(), null, null, turns, pin.guidance(), pin.model(), pin.skillText(), pin.mcpTools(), pin.timeoutSeconds());
        if (access.book instanceof MysqlRuns)
            return run(new MysqlRuns.Embedded(attempt, pin.target(), pin.timeoutSeconds(), false, null, null), progress);
        return Result.from(registry.execute(pin.target(), execution, pin.mcpTools(), worker -> progress.admitted()
                ? worker.run(attempt, progress::stage, progress::pid) : Execution.Outcome.cancelled()));
    }

    Config visible(Accounts.Identity actor) {
        var view = current;
        if (actor.allows("applications.view")) return view;
        return new Config(view.version, view.applications.stream().map(app ->
                new App(app.id(), "", app.enabled(), app.quota(), app.routes(), null)).toList());
    }

    synchronized Config publish(JsonNode body) throws IOException {
        return publish(body, null);
    }

    synchronized Config publish(JsonNode body, Accounts.Identity actor) throws IOException {
        return publish(body, actor, false);
    }

    private Config publish(JsonNode body, Accounts.Identity actor, boolean bindingEditor) throws IOException {
        Config proposed;
        try { proposed = JSON.treeToValue(body, Config.class); }
        catch (com.fasterxml.jackson.core.JsonProcessingException invalid) { throw new IllegalArgumentException(); }
        if (current.version != proposed.version) throw new Registry.Conflict("接入配置已更新，请刷新");
        require(proposed.applications != null && proposed.applications.size() <= 50);
        if (actor != null && !actor.allows("applications.view")) {
            ConsolePermissions.require(actor, "bindings.view");
            var restored = new ArrayList<App>();
            for (var app : proposed.applications) {
                require(app != null && "".equals(app.credential()) && app.lookup() == null);
                var original = current.applications.stream().filter(a -> a.id().equals(app.id()))
                        .findFirst().orElseThrow(SecurityException::new);
                restored.add(new App(app.id(), original.credential(), app.enabled(), app.quota(), app.routes(), original.lookup()));
            }
            proposed = new Config(proposed.version, restored);
        }
        var ids = new HashSet<String>();
        var credentials = new HashSet<String>();
        for (var app : proposed.applications) {
            require(app != null && app.id() != null && app.id().matches("[a-z][a-z0-9_-]{0,39}")
                    && ids.add(app.id()) && (systems == null || !systems.managed(app.id())));
            boolean internal = app.id().equals(host.initial().id());
            if (internal) require("".equals(app.credential()) && app.lookup() == null);
            else
                require(app.credential() != null && app.credential().matches("KUMO_CLIENT_[A-Z0-9_]{1,48}")
                    && credentials.add(app.credential()));
            require(app.quota() >= 1 && app.quota() <= registry.concurrency && app.routes() != null);
            // Keep old, unavailable routes editable one at a time. Dispatch always binds again.
            var previous = applications().stream().filter(a -> a.enabled() && a.id().equals(app.id()))
                    .findFirst().map(App::routes).orElse(List.of());
            for (var r : app.routes()) {
                require(r != null);
                identifier(r.projectId());
                identifier(r.node());
                identifier(r.agentId());
                require(app.route(r.projectId(), r.node()) == r);
                if (internal) host.validateRoute(r);
                if ((!internal || !bindingEditor) && r.source() != null) app.route(r.projectId(), r.source());
                if (app.enabled() && !previous.contains(r)) bind(app, r);
            }
        }
        // A stopped application retains its identity and audit history.
        var complete = new ArrayList<>(proposed.applications);
        if (ids.add(host.initial().id())) complete.add(hostApp());
        for (var previous : current.applications) require(ids.contains(previous.id()));
        var next = new Config(current.version + 1, List.copyOf(complete));
        if (actor != null) ConsolePermissions.access(actor, current, next);
        synchronized (access.book) {
            Registry.save(file, next);
            current = next;
            access.book.revoke(this);
        }
        return current;
    }

    synchronized Map<String,Integer> editBinding(JsonNode body) throws IOException {
        String id = body.path("appId").asText(), project = body.path("projectId").asText();
        String node = body.path("node").asText(), action = body.path("action").asText();
        boolean delete = "delete".equals(action);
        require(Set.of("create","edit","delete").contains(action) && body.size() == (delete ? 5 : 7));
        if (!body.path("version").isInt() || body.path("version").intValue() != current.version)
            throw new Registry.Conflict("绑定版本已变化，请刷新");
        var old = current.applications.stream().filter(a -> a.id().equals(id)).findFirst()
                .orElseThrow(() -> new Denied(404, "接入系统不存在"));
        var routes = new ArrayList<>(old.routes());
        var prior = routes.stream().filter(r -> r.projectId().equals(project) && r.node().equals(node))
                .findFirst().orElse(null);
        if (action.equals("create") != (prior == null)) throw new Registry.Conflict("绑定已存在或已移除");
        if (prior != null) routes.remove(prior);
        if (!delete) {
            String agent = body.path("agentId").asText(), env = body.path("environmentId").asText();
            identifier(agent);
            identifier(env);
            registry.bind(agent, id, env);
            var route = host.binding(old, project, node, agent, env, prior);
            routes.add(route);
        }
        var replacement = new App(id, old.credential(), old.enabled(), old.quota(), List.copyOf(routes), old.lookup());
        var apps = current.applications.stream().map(a -> a == old ? replacement : a).toList();
        var updated = publish(JSON.valueToTree(new Config(current.version, apps)), null, true);
        return Map.of("version", updated.version);
    }

    List<Map<String, String>> preview(JsonNode body) {
        var app = applications().stream().filter(a -> a.enabled() && a.id().equals(body.path("appId").asText()))
                .findFirst().orElseThrow(() -> new Denied(403, "应用不可用"));
        if (!app.id().equals(host.initial().id())) access.checkCredential(app);
        var request = new Request(body.path("projectId").textValue(), body.path("requirementId").textValue(),
                body.path("node").textValue(), "", false, "ask", null);
        return resolve(app, request).stream().map(target -> {
            var route = app.route(request.projectId(), target.node());
            var pin = bind(app, route);
            if (!route.allowCapabilities() && pin.needsGrant()) throw new Denied(403, "节点未授权 Skill 或 MCP");
            return Map.of("node", target.node(), "title", target.title(), "revision", target.revision(),
                    "agentId", pin.agentId());
        }).toList();
    }
}
