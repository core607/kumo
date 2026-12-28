package kumo;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.concurrent.Semaphore;

/** Append-only versions. A run pins references, never provider credentials. */
final class Registry {
    record Agent(String id, String name, String prompt, String environment, boolean enabled, int version,
                 String updatedAt, String updatedBy, String model, List<Capabilities.Skill> skills, List<String> mcpTools,
                 String engine, boolean deleted) {
        Agent {
            engine = engine == null ? EngineCatalog.DEFAULT : engine;
            model = model == null ? "" : model;
            skills = skills == null ? List.of() : List.copyOf(skills);
            mcpTools = mcpTools == null ? List.of() : List.copyOf(mcpTools);
        }
    }
    record Environment(String id, String name, int timeoutSeconds, int version, String updatedAt, boolean inherited) {}
    record Pin(String agentId, int agentVersion, String environmentId, int environmentVersion, int timeoutSeconds,
               String model, List<Capabilities.Skill> skills, List<String> mcpTools,
               String engineId, int engineVersion, int modelVersion, WorkerDispatch.Target target) {
        String provider(Execution old) { return target == null ? old.provider() : target.provider(); }
        String location(Execution old) { return target == null ? old.location() : target.location(); }
        Pin(String agent, int revision, String env, int envRevision, int seconds, String model,
            List<Capabilities.Skill> skills, List<String> tools) {
            this(agent, revision, env, envRevision, seconds, model, skills, tools, EngineCatalog.DEFAULT, 1, 0, null);
        }
    }
    record Binding(Pin pin, String prompt, String skillText) {}
    record Catalog(List<Agent> agents, List<Environment> environments) {}
    record Snapshot(String instanceId, Catalog catalog, ResourcePolicy policy) {}
    static final class Conflict extends RuntimeException {
        Conflict(String message) { super(message); }
    }
    private static final ObjectMapper JSON = new ObjectMapper();
    private final Path file;
    private Catalog catalog;
    // Reducing the limit may leave a negative balance. Existing holders finish normally and
    // the original fair queue remains intact until enough permits have been returned.
    private static final class Slots extends Semaphore {
        Slots(int count) { super(count, true); }
        void adjust(int delta) {
            if (delta > 0) release(delta);
            else if (delta < 0) reducePermits(-delta);
        }
    }
    private final Slots slots;
    private final Path policyFile;
    private ResourcePolicy policy;
    private volatile boolean closing;
    private String instanceId = UUID.randomUUID().toString();
    final int concurrency;
    final int maxTimeoutSeconds;
    final String model;
    final Capabilities capabilities;
    final EngineCatalog engines;
    WorkerDispatch workers;

    synchronized void catalogChanged(ModelServices services, List<String> tools) {
        var view = services.view(policy);
        var models = view.items().stream().filter(ModelServices.Model::enabled).map(ModelServices.Model::id).toList();
        capabilities.view = new Capabilities.View(models, capabilities.view.skills(), List.copyOf(tools));
        policy = new ResourcePolicy(policy.version(), policy.concurrency(), view.defaultModel(), List.of(),
                policy.disabledTools(), policy.disabledModels());
        instanceId = UUID.randomUUID().toString();
    }

    Execution.Outcome execute(WorkerDispatch.Target target, Execution fallback, List<String> tools,
                              Function<Execution,Execution.Outcome> run) {
        return workers == null ? dispatch(() -> run.apply(fallback)) : workers.execute(target, fallback, tools, run);
    }

    Registry(Path dir, Execution execution) throws IOException {
        this(dir, execution, System.getenv());
    }

    Registry(Path dir, Execution execution, Map<String,String> config) throws IOException {
        file = dir.resolve("registry.json");
        engines = new EngineCatalog(dir, config.get("KUMO_WORKER_IMAGE"));
        concurrency = Integer.parseInt(config.getOrDefault("KUMO_MAX_JOBS", "2"));
        if (concurrency < 1 || concurrency > 16) throw new IllegalArgumentException("Invalid KUMO_MAX_JOBS");
        maxTimeoutSeconds = BuiltinHarness.timeout(execution);
        boolean sdk = BuiltinHarness.supportsModel(execution.provider());
        model = sdk ? config.getOrDefault("KUMO_MODEL_ID", "") : "";
        capabilities = new Capabilities(model, sdk ? config : Map.of());
        policyFile = dir.resolve("policy.json");
        policy = readPolicy();
        slots = new Slots(Math.min(policy.concurrency(), concurrency));
        if (MysqlCatalog.exists(file)) {
            catalog = MysqlCatalog.read(file, Catalog.class);
            var prior = latest(catalog.environments(), Environment::id).get("default");
            if (prior.inherited() && prior.timeoutSeconds() != maxTimeoutSeconds) {
                var all = new ArrayList<>(catalog.environments());
                all.add(new Environment("default", prior.name(), maxTimeoutSeconds, prior.version() + 1, Instant.now().toString(), true));
                replace(new Catalog(catalog.agents(), all));
            }
        } else {
            String now = Instant.now().toString();
            catalog = new Catalog(List.of(
                new Agent("analyst", "需求分析", "", "default", true, 1, now, "deployment", "", List.of(), List.of(), EngineCatalog.DEFAULT, false),
                new Agent("designer", "技术设计", "", "default", true, 1, now, "deployment", "", List.of(), List.of(), EngineCatalog.DEFAULT, false)),
                List.of(new Environment("default", "默认执行环境", maxTimeoutSeconds, 1, now, true)));
            MysqlCatalog.seed(file, catalog, tx -> {});
            reload();
        }
        MysqlCatalog.onRefresh(dir, this::reload);
    }

    private ResourcePolicy readPolicy() throws IOException {
        return MysqlCatalog.exists(policyFile)
                ? ResourcePolicy.parse(MysqlCatalog.read(policyFile, com.fasterxml.jackson.databind.JsonNode.class))
                : new ResourcePolicy(0, concurrency, model, List.of(), List.of(), List.of());
    }

    private synchronized void reload() throws IOException {
        var next = readPolicy();
        catalog = MysqlCatalog.read(file, Catalog.class);
        slots.adjust(Math.min(next.concurrency(), concurrency) - Math.min(policy.concurrency(), concurrency));
        policy = next;
        instanceId = UUID.randomUUID().toString();
    }

    void shutdown() {
        closing = true;
        if (workers != null) workers.environments.shutdown();
    }

    Execution.Outcome dispatch(Supplier<Execution.Outcome> run) {
        try { slots.acquire(); }
        catch (InterruptedException cancelled) {
            Thread.currentThread().interrupt();
            return Execution.Outcome.cancelled();
        }
        try {
            if (closing || Thread.currentThread().isInterrupted()) return Execution.Outcome.cancelled();
            return run.get();
        } finally { slots.release(); }
    }

    static void save(Path file, Object value) throws IOException {
        save(file, value, tx -> {});
    }

    static void save(Path file, Object value, MysqlCatalog.Related related) throws IOException {
        var bytes = JSON.writeValueAsBytes(value);
        if (MysqlCatalog.persist(file, bytes, related)) return;
        Path tmp = Files.createTempFile(file.getParent(), ".kumo-", ".tmp");
        try {
            Files.write(tmp, bytes);
            try (var channel = FileChannel.open(tmp, StandardOpenOption.WRITE)) { channel.force(true); }
            Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally { Files.deleteIfExists(tmp); }
    }

    private static <T> Map<String,T> latest(List<T> versions, Function<T,String> id) {
        var result = new LinkedHashMap<String,T>();
        versions.forEach(v -> result.put(id.apply(v), v));
        return result;
    }

    synchronized Catalog current() {
        return new Catalog(latest(catalog.agents(), Agent::id).values().stream().filter(a -> !a.deleted()).toList(),
                List.copyOf(latest(catalog.environments(), Environment::id).values()));
    }

    synchronized Snapshot snapshot() {
        return new Snapshot(instanceId, current(), policy.visible(capabilities.view, concurrency));
    }

    synchronized ResourcePolicy publish(ResourcePolicy request) throws IOException {
        var next = policy.update(request, capabilities.view, concurrency);
        save(policyFile, next);
        slots.adjust(next.concurrency() - Math.min(policy.concurrency(), concurrency));
        policy = next;
        instanceId = UUID.randomUUID().toString();
        return policy.visible(capabilities.view, concurrency);
    }

    record AgentVersion(String id, int version) {}

    synchronized Map<AgentVersion,String> agentNames() {
        var names = new HashMap<AgentVersion,String>();
        for (var agent : catalog.agents()) names.put(new AgentVersion(agent.id(), agent.version()), agent.name());
        return names;
    }

    synchronized List<?> versions(String kind, String id) {
        return kind.equals("agents") ? catalog.agents().stream().filter(a -> a.id().equals(id)).toList()
                : catalog.environments().stream().filter(e -> e.id().equals(id)).toList();
    }

    private static String name(String id, String name, int expected, int actual) {
        if (!id.matches("[a-z][a-z0-9_-]{0,39}") || name.isBlank() || name.length() > 60
                || name.chars().anyMatch(Character::isISOControl)) throw new IllegalArgumentException();
        if (expected != actual) throw new Conflict("版本已更新，请刷新后重新编辑");
        return name.strip();
    }

    synchronized Agent publish(String id, int version, String title, String prompt, String environment, boolean enabled,
                               String selected, List<Capabilities.Skill> skills, List<String> tools) throws IOException {
        return publish(id, version, title, prompt, environment, enabled, selected, skills, tools, "shared-admin", null);
    }

    synchronized Agent publish(String id, int version, String title, String prompt, String environment, boolean enabled,
                               String selected, List<Capabilities.Skill> skills, List<String> tools, String actor, String engine) throws IOException {
        if (id.isEmpty() && version == 0) {
            if (prompt.isBlank()) throw new IllegalArgumentException();
            id = "a_" + UUID.randomUUID().toString().replace("-", "");
        }
        var previous = latest(catalog.agents(), Agent::id).get(id);
        if (previous != null && previous.deleted()) throw new Conflict("该 Agent 已删除");
        if (environment == null) environment = previous == null ? "default" : previous.environment();
        if (engine == null) engine = previous == null ? EngineCatalog.DEFAULT : previous.engine();
        if (prompt.length() > 2000 || !latest(catalog.environments(), Environment::id).containsKey(environment))
            throw new IllegalArgumentException();
        String label = name(id, title, version, versions("agents", id).size());
        var prior = previous;
        // Older clients omit these fields when toggling an agent. Never silently drop existing restrictions.
        if (selected == null) selected = prior == null ? "" : prior.model();
        if (tools == null) tools = prior == null ? List.of() : prior.mcpTools();
        if (skills == null) skills = prior == null ? List.of() : prior.skills();
        boolean disableOnly = !enabled && prior != null && prior.skills().equals(skills)
                && prior.name().equals(label) && prior.prompt().equals(prompt) && prior.environment().equals(environment)
                && prior.mcpTools().equals(tools) && prior.model().equals(selected) && prior.engine().equals(engine);
        if (!disableOnly) {
            engines.resolve(engine);
            skills = capabilities.resolve(skills);
            capabilities.validate(policy.select(selected, skills, tools, capabilities.view), skills, tools);
        }
        var next = new Agent(id, label, prompt, environment, enabled, version + 1, Instant.now().toString(),
                actor, selected, skills, tools, engine, false);
        var agents = new ArrayList<>(catalog.agents());
        agents.add(next);
        replace(new Catalog(agents, catalog.environments()));
        return next;
    }

    synchronized Agent removeAgent(String id, int version, String actor) throws IOException {
        Agent old = latest(catalog.agents(), Agent::id).get(id);
        if (old == null || old.deleted() || old.version() != version) throw new Conflict("Agent 不存在或版本已更新");
        if (Set.of("analyst", "designer").contains(id)) throw new Conflict("内置示例仍在使用该 Agent");
        var tombstone = new Agent(id, old.name(), "", old.environment(), false, version + 1,
                Instant.now().toString(), actor, "", List.of(), List.of(), old.engine(), true);
        var all = new ArrayList<>(catalog.agents());
        all.add(tombstone);
        replace(new Catalog(all, catalog.environments()));
        return tombstone;
    }

    synchronized Environment publish(String id, int version, String title, int seconds) throws IOException {
        if (seconds < 1 || seconds > maxTimeoutSeconds) throw new IllegalArgumentException();
        String label = name(id, title, version, versions("environments", id).size());
        var next = new Environment(id, label, seconds, version + 1, Instant.now().toString(), false);
        var environments = new ArrayList<>(catalog.environments());
        environments.add(next);
        replace(new Catalog(catalog.agents(), environments));
        return next;
    }

    private void replace(Catalog next) throws IOException {
        save(file, next);
        catalog = next;
    }

    synchronized Binding bindConfirmed(String id, String expectedInstance) {
        if (!instanceId.equals(expectedInstance)) throw new Conflict("服务或资源策略已更新，请重新确认执行配置");
        return bind(id);
    }

    synchronized Binding bind(String id) {
        return bind(id, null, null);
    }

    synchronized Binding bind(String id, String application, String environmentId) {
        Agent agent = latest(catalog.agents(), Agent::id).get(id);
        if (agent == null || !agent.enabled()) throw new Conflict("Agent 不可用，请检查发布状态");
        Environment env = latest(catalog.environments(), Environment::id).get(agent.environment());
        if (env == null) throw new Conflict("找不到执行环境，请检查 Agent 配置");
        var engine = engines.resolve(agent.engine());
        if (!engine.builtin() && workers == null) throw new Conflict("自定义执行引擎需要绑定 Kubernetes 执行环境");
        String selected = policy.select(agent.model(), agent.skills(), agent.mcpTools(), capabilities.view);
        String instructions = capabilities.validate(selected, agent.skills(), agent.mcpTools());
        var target = workers == null ? null : workers.pin(application, environmentId, engine, selected, agent.mcpTools());
        var destination = target == null ? null : target.environment();
        return new Binding(new Pin(id, agent.version(), destination == null ? env.id() : destination.id(),
                destination == null ? env.version() : destination.version(),
                destination == null ? Math.min(env.timeoutSeconds(), maxTimeoutSeconds) : destination.timeoutSeconds(),
                selected, agent.skills(), agent.mcpTools(), engine.id(), engine.version(),
                target == null ? 0 : target.modelVersion(), target),
                agent.prompt(), instructions);
    }
}
