package kumo;

import com.fasterxml.jackson.annotation.JsonUnwrapped;
import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.function.Consumer;

/** The environment owns placement and fixed allocations. The execution engine supplies the image. */
final class ExecutionEnvironments {
    record Spec(String id, String name, int version, boolean enabled, String location, String clusterId,
                String namespace, String pullSecret, int cpuMillis, int memoryMiB, int timeoutSeconds,
                int capacity, Map<String, Integer> allocations) {
        Spec { allocations = Map.copyOf(allocations); }
    }
    record View(@JsonUnwrapped Spec environment, Map<String, Integer> used, int testing) {}
    record Pin(String id, int version, String location, ClusterCatalog.Pin cluster, String namespace,
               String pullSecret, int cpuMillis, int memoryMiB, int timeoutSeconds) {
        Pin {
            if (cluster == null ? !"local".equals(location) : !"kubernetes".equals(location))
                throw new IllegalArgumentException("执行环境与集群快照不一致");
        }
    }
    private record Probe(String id, Pin pin, String image) {}
    private record State(List<Spec> versions, Set<String> deleted, List<Probe> probes) {}

    private final Path file;
    private final ClusterCatalog clusters;
    private final String python, builtinImage;
    private final boolean localAvailable;
    private final Map<String, Map<String, Integer>> use = new HashMap<>();
    private final Map<Probe,Slot> unfinished = new HashMap<>();
    private State state;
    private boolean stopping;

    ExecutionEnvironments(Path data, ClusterCatalog clusters, Execution deployment, String python,
                          int concurrency, String builtinImage) throws IOException {
        this.clusters = clusters;
        this.python = python;
        this.builtinImage = builtinImage;
        localAvailable = "local".equals(deployment.location());
        file = data.resolve("execution-environments.json");
        if (!MysqlCatalog.exists(file)) {
            String namespace = clusters.list().stream().filter(ClusterCatalog.View::builtin)
                    .map(ClusterCatalog.View::namespace).findFirst().orElse("default");
            int timeout = BuiltinHarness.timeout(deployment);
            var initial = new Spec("default", "默认环境", 1, true, deployment.location(),
                    localAvailable ? "" : "in-cluster", localAvailable ? "" : namespace, "", 500, 1024, timeout,
                    concurrency, Map.of("sample", concurrency));
            MysqlCatalog.seed(file, new State(List.of(initial), Set.of(), List.of()),
                    tx -> MysqlQueue.configure(tx.db(), initial.id, 0, initial.capacity, initial.allocations));
        }
        reload();
        // Another replica may still be running a shared probe. Never claim it as abandoned on startup.
        if (MysqlCatalog.credentials(data) == null) for (var probe : state.probes)
            unfinished.put(probe, new Slot(use.computeIfAbsent(probe.pin.id, k -> new HashMap<>()), ""));
        MysqlCatalog.onRefresh(data, this::reload);
    }

    private synchronized void reload() throws IOException {
        state = MysqlCatalog.read(file, State.class);
        notifyAll();
    }

    private void store(State next) throws IOException {
        Registry.save(file, next);
        state = next;
    }

    synchronized List<Spec> list() {
        var latest = new LinkedHashMap<String, Spec>();
        for (var spec : state.versions) if (!state.deleted.contains(spec.id)) latest.put(spec.id, spec);
        return List.copyOf(latest.values());
    }

    private Spec latest(String id) {
        return list().stream().filter(s -> s.id.equals(id)).findFirst()
                .orElseThrow(() -> new Registry.Conflict("执行环境不存在"));
    }

    private Spec checked(String id, int version) {
        Spec spec = latest(id);
        if (spec.version != version) throw new Registry.Conflict("执行环境已更新，请刷新");
        return spec;
    }

    private View view(Spec spec) {
        var used = new TreeMap<>(use.getOrDefault(spec.id, Map.of()));
        int testing = used.getOrDefault("", 0);
        used.remove("");
        return new View(spec, used, testing);
    }

    Object handle(String route, JsonNode body, Map<String,String> applications, Collection<String> references)
            throws IOException {
        if (body == null && route.equals("/execution-environments")) {
            synchronized (this) {
                var apps = applications.entrySet().stream().map(e -> Map.of("id", e.getKey(), "name", e.getValue())).toList();
                var options = clusters.list().stream().map(c -> Map.of("id", c.id(), "name", c.name(),
                        "enabled", c.enabled(), "namespace", c.namespace())).toList();
                return Map.of("environments", list().stream().map(this::view).toList(), "applications", apps,
                        "clusters", options, "localAvailable", localAvailable);
            }
        }
        if (body == null || !body.path("id").isTextual() || !body.path("version").isInt())
            throw new IllegalArgumentException("请检查执行环境参数");
        String id = body.get("id").textValue();
        int version = body.get("version").intValue();
        return switch (route) {
            case "/execution-environments" -> publish(body, applications.keySet());
            case "/execution-environments/delete" -> delete(id, version, references);
            case "/execution-environments/test" -> test(id, version);
            default -> throw new IllegalArgumentException("未知执行环境操作");
        };
    }

    private synchronized View publish(JsonNode body, Set<String> apps) throws IOException {
        for (var key : List.of("timeoutSeconds", "capacity", "cpuMillis", "memoryMiB"))
            if (!body.path(key).isInt()) throw new IllegalArgumentException("资源参数须为整数");
        for (var value : body.path("allocations"))
            if (!value.isInt()) throw new IllegalArgumentException("系统额度须为整数");
        Spec form;
        try { form = Access.JSON.treeToValue(body, Spec.class); }
        catch (IOException | RuntimeException invalid) { throw new IllegalArgumentException("请检查执行环境参数"); }
        if (!body.path("enabled").isBoolean() || form.name == null || form.name.isBlank() || form.name.length() > 60
                || form.name.chars().anyMatch(Character::isISOControl) || form.capacity < 1 || form.capacity > 256
                || form.timeoutSeconds < 1 || form.timeoutSeconds > 3600 || form.version < 0 ||
                !body.path("allocations").isObject() || !apps.containsAll(form.allocations.keySet()))
            throw new IllegalArgumentException("请检查名称、超时、容量与系统分配");
        String id = form.id;
        if (id.isEmpty()) {
            if (form.version != 0) throw new IllegalArgumentException("新增环境版本应为 0");
            id = "env-" + UUID.randomUUID();
        } else checked(id, form.version);
        for (Spec other : list())
            if (!other.id.equals(id) && other.name.equalsIgnoreCase(form.name.strip())) throw new Registry.Conflict("环境名称已存在");
        if ("kubernetes".equals(form.location)) {
            if (form.clusterId == null || form.clusterId.isBlank() || form.namespace == null ||
                    !form.namespace.matches("[a-z0-9](?:[-a-z0-9]{0,61}[a-z0-9])?"))
                throw new IllegalArgumentException("请选择集群并填写有效的命名空间");
            if (form.enabled) clusters.pin(form.clusterId);
            new JobTransport.Resources(form.cpuMillis, form.memoryMiB, form.pullSecret);
        } else if (!"local".equals(form.location) || !localAvailable || !"".equals(form.clusterId)
                || !"".equals(form.namespace) || !"".equals(form.pullSecret))
            throw new IllegalArgumentException("当前部署不支持此运行位置");
        if (form.allocations.values().stream().anyMatch(n -> n < 0)
                || form.allocations.values().stream().mapToLong(Integer::longValue).sum() > form.capacity)
            throw new IllegalArgumentException("系统额度不能为负数或超过总容量");
        var running = use.getOrDefault(id, Map.of());
        if (total(running) > form.capacity || running.entrySet().stream().anyMatch(e -> !e.getKey().isEmpty() &&
                e.getValue() > form.allocations.getOrDefault(e.getKey(), 0))) throw new Registry.Conflict("额度不能低于使用量");
        var spec = new Spec(id, form.name.strip(), form.version + 1, form.enabled, form.location, form.clusterId,
                form.namespace, form.pullSecret, form.cpuMillis, form.memoryMiB, form.timeoutSeconds, form.capacity, form.allocations);
        var versions = new ArrayList<>(state.versions);
        versions.add(spec);
        var next = new State(List.copyOf(versions), state.deleted, state.probes);
        Registry.save(file, next, tx -> MysqlQueue.configure(tx.db(), spec.id, spec.version - 1, spec.capacity, spec.allocations));
        state = next;
        notifyAll();
        return view(spec);
    }

    private synchronized Object delete(String id, int version, Collection<String> references) throws IOException {
        checked(id, version);
        if (id.equals("default")) throw new Registry.Conflict("不能删除默认环境");
        if (!references.isEmpty()) throw new Registry.Conflict("仍有关联引用 " + String.join("、", references));
        if (total(use.getOrDefault(id, Map.of())) > 0) throw new Registry.Conflict("环境仍有任务执行或等待回收");
        var deleted = new HashSet<>(state.deleted);
        deleted.add(id);
        var next = new State(state.versions, Set.copyOf(deleted), state.probes);
        Registry.save(file, next, tx -> MysqlQueue.configure(tx.db(), id, version, 0, Map.of()));
        state = next;
        notifyAll();
        return Map.of("id", id);
    }

    private Pin snapshot(Spec spec) {
        var target = spec.location.equals("kubernetes") ? clusters.pin(spec.clusterId) : null;
        if (target == null && !localAvailable) throw new Registry.Conflict("本机执行不可用");
        return new Pin(spec.id, spec.version, spec.location, target, spec.namespace, spec.pullSecret,
                spec.cpuMillis, spec.memoryMiB, spec.timeoutSeconds);
    }

    synchronized Pin pin(String id, String app) {
        Spec spec = latest(id);
        if (!spec.enabled) throw new Registry.Conflict("执行环境已停用");
        if (spec.allocations.getOrDefault(app, 0) < 1)
            throw new Registry.Conflict("该系统在此环境没有执行额度");
        return snapshot(spec);
    }

    boolean available(String id, String app) {
        try { pin(id, app); return true; }
        catch (Registry.Conflict unavailable) { return false; }
    }

    private static int total(Map<String, Integer> running) {
        return running.values().stream().mapToInt(Integer::intValue).sum();
    }

    final class Slot implements AutoCloseable {
        private final Map<String,Integer> running;
        private final String app;
        private boolean pending, closed;
        private Slot(Map<String,Integer> running, String app) {
            this.running = running;
            this.app = app;
            running.merge(app, 1, Integer::sum);
        }
        void pending() { synchronized (ExecutionEnvironments.this) { pending = true; } }
        void recovered() { synchronized (ExecutionEnvironments.this) { pending = false; close(); } }
        @Override public void close() {
            synchronized (ExecutionEnvironments.this) {
                if (pending || closed) return;
                closed = true;
                running.compute(app, (k, count) -> count == 1 ? null : count - 1);
                ExecutionEnvironments.this.notifyAll();
            }
        }
    }

    synchronized Slot acquire(Pin pin, String app) throws InterruptedException {
        var running = use.computeIfAbsent(pin.id, k -> new HashMap<>());
        while (!stopping && !Thread.currentThread().isInterrupted()) {
            var spec = latest(pin.id);
            int limit = spec.allocations.getOrDefault(app, 0);
            if (limit == 0) throw new Registry.Conflict("系统额度已撤销");
            if (limit > running.getOrDefault(app, 0) && total(running) < spec.capacity) return new Slot(running, app);
            wait();
        }
        throw new InterruptedException();
    }

    synchronized void shutdown() {
        stopping = true;
        notifyAll();
    }

    private JobTransport job(Pin pin, ClusterTarget target, String provider, String image,
                             Map<String,String> env, Consumer<String> check) {
        var resources = new JobTransport.Resources(pin.cpuMillis, pin.memoryMiB, pin.pullSecret);
        return new JobTransport(provider, image, pin.timeoutSeconds, 1, pin.namespace, target.command(), resources, env, check);
    }

    Execution launch(Pin pin, String provider, String image, Map<String,String> workerEnv, Execution local) {
        BuiltinHarness.validateTarget(provider, pin.cluster != null);
        if (pin.cluster == null) {
            if (!localAvailable || local == null || !local.location().equals("local") || !provider.equals(local.provider()))
                throw new Registry.Conflict("本机无法运行所选引擎");
            return local;
        }
        var settings = BuiltinHarness.settings(provider, workerEnv);
        return new Execution("kubernetes", provider, (input, events) -> {
            try (var target = clusters.open(pin.cluster.id(), pin.cluster.version())) {
                return job(pin, target, provider, image, settings, null).send(input, events);
            }
        });
    }

    void recover(Pin pin, String provider, String image, String runId, String attemptId) throws IOException, InterruptedException {
        if (pin.cluster == null) throw new IOException("Local process ownership unconfirmed");
        try (var target = clusters.open(pin.cluster.id(), pin.cluster.version())) {
            job(pin, target, provider, image, Map.of(), null).recover(runId, attemptId);
        }
    }

    private synchronized void track(Probe probe, boolean start) throws IOException {
        var probes = new ArrayList<>(state.probes);
        if (start) probes.add(probe);
        else probes.remove(probe);
        store(new State(state.versions, state.deleted, List.copyOf(probes)));
    }

    synchronized boolean probing(String cluster) {
        return state.probes.stream().anyMatch(p -> p.pin.cluster != null && cluster.equals(p.pin.cluster.id()));
    }

    // Model checks run through the same built-in transport, without a business session.
    Execution.Outcome checkModel(String provider, Map<String,String> settings, Attempt request) throws IOException {
        reconcile("default");
        Pin pin;
        Slot slot;
        synchronized (this) {
            var spec = latest("default");
            if (!spec.enabled) throw new Registry.Conflict("默认环境已停用");
            pin = snapshot(spec);
            var running = use.computeIfAbsent(pin.id, k -> new HashMap<>());
            if (stopping || total(running) >= spec.capacity) throw new Registry.Conflict("默认环境没有空闲名额");
            slot = new Slot(running, "");
        }
        try (slot) {
            var local = pin.cluster == null ? BuiltinHarness.local(provider, python, settings) : null;
            var execution = launch(pin, provider, builtinImage, settings, local);
            var probe = new Probe(request.runId(), pin, builtinImage);
            if (pin.cluster != null) track(probe, true);
            var result = execution.run(request, ignored -> {});
            if (pin.cluster != null) {
                if ("cleanup_pending".equals(result.status())) {
                    slot.pending();
                    synchronized (this) { unfinished.put(probe, slot); }
                } else track(probe, false);
            }
            return result;
        }
    }

    private void reconcile(String id) throws IOException {
        Probe prior;
        Slot held;
        synchronized (this) {
            prior = unfinished.keySet().stream().filter(p -> p.pin.id.equals(id)).findFirst().orElse(null);
            if (prior == null) return;
            held = unfinished.remove(prior);
        }
        try {
            recover(prior.pin, "python-probe", prior.image, prior.id, prior.id);
            track(prior, false);
            held.recovered();
        } catch (IOException | InterruptedException | RuntimeException failure) {
            synchronized (this) { unfinished.put(prior, held); }
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
            throw new Registry.Conflict("上次自检资源尚未确认回收，请核实原集群");
        }
    }

    private EnvironmentCheck.Report test(String id, int version) throws IOException {
        synchronized (this) { checked(id, version); }
        reconcile(id);
        Pin pin;
        Slot slot;
        synchronized (this) {
            var spec = checked(id, version);
            pin = snapshot(spec);
            var running = use.computeIfAbsent(id, k -> new HashMap<>());
            if (stopping || total(running) >= spec.capacity) throw new Registry.Conflict("当前环境没有空闲名额");
            slot = new Slot(running, "");
        }
        try (slot) {
            var check = new EnvironmentCheck(pin.cluster != null);
            var probe = new Probe(UUID.randomUUID().toString(), pin, builtinImage);
            try (var target = pin.cluster == null ? null : clusters.open(pin.cluster.id(), pin.cluster.version())) {
                var execution = target == null ? PythonWorker.selfCheck(python, pin.timeoutSeconds) :
                        new Execution("kubernetes", "python-probe", job(pin, target, "python-probe", builtinImage, Map.of(), check::stage));
                if (target != null) track(probe, true);
                var report = check.run(execution, probe.id);
                if (!report.cleanupConfirmed()) {
                    slot.pending();
                    if (target != null) synchronized (this) { unfinished.put(probe, slot); }
                } else if (target != null) track(probe, false);
                return report;
            } catch (IOException | RuntimeException invalid) {
                return check.failure();
            }
        }
    }
}
