package kumo;

import java.io.IOException;
import java.nio.file.Path;
import java.util.*;
import java.util.function.Function;

/** Place workers using immutable references. Credentials exist only in the one-shot transport. */
final class WorkerDispatch {
    record Target(String application, ExecutionEnvironments.Pin environment, String provider,
                  String engineId, int engineVersion, String engineName, String model, int modelVersion,
                  Map<String,Integer> tools, String modelName, String environmentName, String clusterName) {
        String location() { return environment == null ? "local" : environment.location(); }

        void describe(Map<String,Object> row) {
            row.put("engineId", engineId);
            row.put("engineName", engineName);
            if (modelName != null) row.put("modelName", modelName);
            if (environmentName != null) row.put("environmentName", environmentName);
            if (clusterName != null) row.put("clusterName", clusterName);
            row.put("engineVersion", engineVersion);
            if (modelVersion > 0) row.put("modelVersion", modelVersion);
            if (environment != null && environment.cluster() != null) {
                row.put("clusterId", environment.cluster().id());
                row.put("clusterVersion", environment.cluster().version());
                row.put("namespace", environment.namespace());
            }
        }
    }

    private final Map<Thread,Target> active = new java.util.concurrent.ConcurrentHashMap<>();
    private final Registry registry;
    private final String python;
    private final Execution deployment;
    private final boolean mock;
    private final boolean policyTool;
    final ModelServices models;
    final SkillCatalog skills;
    final McpCatalog mcp;
    final ClusterCatalog clusters;
    final ExecutionEnvironments environments;
    final SystemCatalog systems;

    WorkerDispatch(Path data, Registry registry, Execution deployment, String python,
                   Map<String,String> config) throws IOException {
        this.registry = registry;
        this.deployment = deployment;
        this.python = python;
        mock = BuiltinHarness.provider(true).equals(deployment.provider()) || "1".equals(config.get("KUMO_MOCK"));
        policyTool = registry.capabilities.view.mcpTools().contains(Capabilities.TOOL);
        var settings = new HashMap<>(config);
        if (mock) settings.put("KUMO_MOCK", "1");
        var store = new CredentialStore(data, settings);
        var bootstrap = new HashMap<>(settings);
        if (!BuiltinHarness.supportsModel(deployment.provider()))
            bootstrap.keySet().removeIf(k -> k.startsWith("KUMO_MODEL_"));
        models = new ModelServices(data, bootstrap);
        skills = new SkillCatalog(data, registry.capabilities);
        mcp = new McpCatalog(data, settings);
        systems = new SystemCatalog(data, store, settings);
        clusters = new ClusterCatalog(data, store);
        environments = new ExecutionEnvironments(data, clusters, deployment, python, registry.concurrency,
                registry.engines.resolve(EngineCatalog.DEFAULT).image());
        refresh();
        MysqlCatalog.onRefresh(data, this::refresh);
    }

    Map<String,Object> testModel(com.fasterxml.jackson.databind.JsonNode body) throws IOException {
        var settings = models.preview(body);
        var id = UUID.randomUUID().toString();
        var attempt = new Attempt(1, id, id, "check", "invoke", 0, "Reply briefly to confirm connectivity.",
                null, null, List.of(), "", settings.get("KUMO_MODEL_REF"), "", List.of(), 75);
        var result = environments.checkModel(BuiltinHarness.provider(mock), settings, attempt);
        return result.status().equals("succeeded") ? Map.of("ok", true)
                : Map.of("ok", false, "message", result.diagnostic().message());
    }

    String provider() {
        return models.view().defaultModel().isEmpty() ? deployment.provider() : BuiltinHarness.provider(mock);
    }

    void refresh() {
        var tools = new ArrayList<>(mcp.tools());
        if (policyTool) tools.addFirst(Capabilities.TOOL);
        registry.catalogChanged(models, tools);
        active.forEach((thread, target) -> {
            if (!authorized(target) && active.remove(thread, target)) thread.interrupt();
        });
    }

    private boolean authorized(Target target) {
        try {
            if (target.modelVersion() > 0 && !models.granted(target.model(), target.modelVersion())) return false;
            if (!target.tools().isEmpty()) mcp.environment(List.copyOf(target.tools().keySet()), target.tools());
            return true;
        } catch (IOException | Registry.Conflict revoked) { return false; }
    }

    Target pin(String application, String environment, EngineCatalog.Engine engine, String model, List<String> tools) {
        var resolved = model.isEmpty() ? null : models.resolve(model);
        if (!tools.isEmpty() && resolved != null && !resolved.supportsToolCall())
            throw new Registry.Conflict("所选模型未启用工具调用");
        var destination = application == null ? null : environments.pin(environment, application);
        boolean job = destination != null && destination.cluster() != null;
        String provider = !engine.builtin() ? "custom" : resolved != null ? BuiltinHarness.provider(mock)
                : deployment.provider();
        String problem = engine.placementProblem(job);
        if (!problem.isEmpty()) throw new Registry.Conflict(problem);
        if (job && provider.equals("offline")) throw new Registry.Conflict("离线 JVM 模板仅支持本机运行");
        if (!tools.isEmpty() && !BuiltinHarness.supportsModel(provider))
            throw new Registry.Conflict("当前引擎无法调用所选工具");
        BuiltinHarness.validateTarget(provider, job);
        return new Target(application, destination, provider, engine.id(), engine.version(), engine.name(),
                model, resolved == null ? 0 : resolved.version(), mcp.pin(tools),
                resolved == null ? null : resolved.name(),
                destination == null ? null : environments.list().stream().filter(e -> e.id().equals(destination.id())
                        && e.version() == destination.version()).findFirst().map(ExecutionEnvironments.Spec::name).orElse(null),
                !job ? null : clusters.list().stream().filter(c -> c.id().equals(destination.cluster().id())
                        && c.version() == destination.cluster().version()).findFirst().map(ClusterCatalog.View::name).orElse(null));
    }

    Execution prepare(Target target, Execution fallback, List<String> tools) throws IOException {
        var engine = registry.engines.pinned(target.engineId(), target.engineVersion());
        var settings = new HashMap<String,String>();
        if (target.modelVersion() > 0) settings.putAll(models.environment(target.model(), target.modelVersion()));
        settings.putAll(mcp.environment(tools, target.tools()));
        if (tools.contains(Capabilities.TOOL)) {
            if (!policyTool) throw new Registry.Conflict("工具授权已撤销");
            settings.put("KUMO_MCP_TOOLS", Capabilities.TOOL);
        }
        Execution local = null;
        if (target.location().equals("local")) {
            local = settings.isEmpty() && fallback.provider().equals(target.provider()) ? fallback
                    : BuiltinHarness.local(target.provider(), python, settings);
        }
        var selected = target.environment() == null ? Objects.requireNonNull(local)
                : environments.launch(target.environment(), target.provider(), engine.image(), settings, local);
        if (target.modelVersion() == 0 && target.tools().isEmpty()) return selected;
        return new Execution(selected.location(), selected.provider(), (input, events) -> {
            var thread = Thread.currentThread();
            active.put(thread, target);
            try {
                if (!authorized(target)) throw new InterruptedException();
                long pid = selected.transport().send(input, events);
                if (!active.remove(thread, target) || !authorized(target)) throw new InterruptedException();
                return pid;
            } finally { active.remove(thread); }
        });
    }

    Execution.Outcome execute(Target target, Execution fallback, List<String> tools,
                              Function<Execution,Execution.Outcome> action) {
        try {
            if (target == null) return registry.dispatch(() -> action.apply(fallback));
            if (target.environment() == null) {
                var local = prepare(target, fallback, tools);
                return registry.dispatch(() -> action.apply(local));
            }
            try (var slot = environments.acquire(target.environment(), target.application())) {
                if (Thread.currentThread().isInterrupted()) return Execution.Outcome.cancelled();
                var result = action.apply(prepare(target, fallback, tools));
                if ("cleanup_pending".equals(result.status())) slot.pending();
                return result;
            }
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
            return Execution.Outcome.cancelled();
        } catch (IOException | IllegalArgumentException | Registry.Conflict failure) {
            return new Execution.Outcome(0, "failed", Execution.Diagnostic.failure("environment_unavailable"));
        }
    }

    void recover(Target target, String runId, String attemptId) throws IOException {
        try {
            if (target != null && target.environment() != null) {
                var image = registry.engines.pinned(target.engineId(), target.engineVersion()).image();
                environments.recover(target.environment(), target.provider(), image, runId, attemptId);
            } else if (deployment.transport() instanceof JobTransport jobs) jobs.recover(runId, attemptId);
            else throw new IOException("Original execution target unavailable");
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
            throw new IOException("Recovery interrupted", stopped);
        }
    }
}
