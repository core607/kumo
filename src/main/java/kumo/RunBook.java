package kumo;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;
import java.util.function.Supplier;
import static kumo.Access.*;

/** Single-writer store. One atomic snapshot covers every child of a submission. */
final class RunBook {
    record Pin(String agentId, int agentVersion, String environmentId, int environmentVersion,
               int timeoutSeconds, String model, String guidance) {}
    record Turn(String instruction, String output) {}
    record Work(String runId, String attemptId, Pin pin, String instruction, List<Turn> history) {}
    record Result(String status, String output, long pid, Object usage, Object diagnostic) {
        static Result failure() {
            return new Result("failed", "", 0, null,
                    Map.of("message", "未确认执行结果", "retryable", false, "code", "unconfirmed"));
        }
    }
    interface Runner {
        Result run(Work work);
        String provider();
    }

    record Batch(long sequence, String id, String app, String key, Request request, List<Step> steps) {}
    static final class Step {
        public String id = uuid(), attemptId = uuid(), createdAt = now(), startedAt, finishedAt;
        public String node, title, revision, session, inputArtifact, material, provider;
        public Pin pin;
        public int version;
        public boolean truncated;
        public Result result;
        String state() { return result != null ? result.status : startedAt == null ? "queued" : "running"; }
        String artifactId() { return version > 0 ? id : null; }
    }

    private static String uuid() { return UUID.randomUUID().toString(); }
    private static String now() { return Instant.now().toString(); }
    private final Map<String, Batch> batches = new LinkedHashMap<>();
    private final Map<String, Thread> active = new HashMap<>();
    private final Map<String, Integer> inUse = new HashMap<>();
    final Supplier<Directory> directory;
    private final Runner runner;
    private final Path root;
    private boolean closing;
    private IOException fault;

    RunBook(Path data, Supplier<Directory> directory, Runner runner) throws IOException {
        this.directory = directory;
        root = Files.createDirectories(data.resolve("submissions"));
        this.runner = runner;
        var all = new ArrayList<Batch>();
        try (var files = Files.newDirectoryStream(root, "*.json")) {
            for (var file : files) all.add(JSON.readValue(file.toFile(), Batch.class));
        }
        all.sort(Comparator.comparingLong(Batch::sequence));
        for (Batch batch : all) {
            batches.put(batch.id, batch);
            for (Step step : batch.steps) {
                if (step.result == null) finish(batch, step, Result.failure());
            }
        }
    }

    private void save(Batch batch) throws IOException {
        if (fault != null) throw fault;
        Path tmp = Files.createTempFile(root, ".submission-", ".tmp");
        try {
            Files.write(tmp, JSON.writeValueAsBytes(batch));
            try (var file = FileChannel.open(tmp, StandardOpenOption.WRITE)) { file.force(true); }
            Files.move(tmp, root.resolve(batch.id + ".json"), StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING);
        } finally { Files.deleteIfExists(tmp); }
    }

    private List<Batch> subject(App app, Request request) {
        return batches.values().stream().filter(b -> b.app.equals(app.id())
                && b.request.projectId().equals(request.projectId())
                && b.request.requirementId().equals(request.requirementId())).toList();
    }

    private static boolean granted(Route route, Step step, Map<String, String> artifacts) {
        if (route == null) return false;
        if (step.inputArtifact == null) return step.material.isEmpty() || route.allowMaterial();
        return route.source() != null && route.source().equals(artifacts.get(step.inputArtifact));
    }

    // Follow the actual artifact and conversation dependencies in submission order.
    // A new binding changes future roles, not the grant on previously accepted work.
    private static Set<String> allowed(App app, List<Batch> history) {
        if (!app.enabled()) return Set.of();
        var visible = new HashSet<String>();
        var blockedSessions = new HashSet<String>();
        var artifacts = new HashMap<String, String>();
        for (Batch batch : history) {
            for (Step s : batch.steps) {
                var route = app.findRoute(batch.request.projectId(), s.node).orElse(null);
                if (blockedSessions.contains(s.session) || !granted(route, s, artifacts)) {
                    blockedSessions.add(s.session);
                    continue;
                }
                visible.add(s.id);
                if (s.artifactId() != null) artifacts.put(s.artifactId(), s.node);
            }
        }
        return visible;
    }

    private boolean visible(App app, Batch batch) {
        if (!app.id().equals(batch.app)) return false;
        var scope = allowed(app, subject(app, batch.request));
        return batch.steps.stream().allMatch(s -> scope.contains(s.id));
    }

    private String replay(App app, String key, Request request, Directory snapshot) {
        if (!snapshot.equals(directory.get()) || !snapshot.applications().contains(app) || !app.enabled())
            throw new Denied(409, "接入配置已更新");
        for (var batch : batches.values()) {
            if (batch.app.equals(app.id()) && batch.key.equals(key)
                    && batch.request.projectId().equals(request.projectId())) {
                if (!visible(app, batch)) throw new Denied(403, "运行未授权");
                if (!batch.request.equals(request)) throw new Denied(409, "请求标识已用于其他内容");
                return batch.id;
            }
        }
        return null;
    }

    String submit(App app, String key, Request request, Directory snapshot) throws IOException {
        synchronized (this) {
            String prior = replay(app, key, request, snapshot);
            if (prior != null) return prior;
        }
        // Resolve outside the state lock. Recheck identity and idempotency before dispatch.
        var targets = snapshot.resolve(app, request);
        synchronized (this) {
            String prior = replay(app, key, request, snapshot);
            if (prior != null) return prior;
            if (closing || fault != null) throw new IOException();
            require(!targets.isEmpty() && targets.size() <= 16);
            var history = subject(app, request);
            var scope = allowed(app, history);
            var steps = new ArrayList<Step>();
            var work = new ArrayList<Work>();
            var nodes = new HashSet<String>();
            for (Target target : targets) {
                require(nodes.add(target.node()) && (request.node() == null || request.node().equals(target.node())));
                var route = app.route(request.projectId(), target.node());
                var step = new Step();
                step.node = target.node();
                step.title = target.title();
                step.revision = target.revision();
                step.provider = runner.provider();
                step.pin = snapshot.bind(route.agentId());
                step.inputArtifact = target.artifactId();
                step.material = material(target, route, history, scope);
                var priorSteps = history.stream().flatMap(b -> b.steps.stream())
                        .filter(s -> s.node.equals(step.node)).toList();
                Step last = priorSteps.isEmpty() ? null : priorSteps.getLast();
                boolean resume = !request.restart() && last != null && scope.contains(last.id)
                        && last.pin.agentId.equals(step.pin.agentId);
                if (resume && last.result == null) throw new Denied(409, "该会话已有任务");
                step.session = resume ? last.session : uuid();
                work.add(context(step, request, history));
                steps.add(step);
            }
            var batch = new Batch(batches.size() + 1L, uuid(), app.id(), key, request, steps);
            save(batch);
            batches.put(batch.id, batch);
            for (int i = 0; i < steps.size(); i++) start(batch, steps.get(i), work.get(i));
            return batch.id;
        }
    }

    private String material(Target target, Route route, List<Batch> history, Set<String> scope) {
        if (target.artifactId() == null) return target.material();
        if (!scope.contains(target.artifactId())) throw new Denied(403, "交付物未授权");
        return history.stream().flatMap(b -> b.steps.stream()).filter(s -> s.node.equals(route.source())
                && target.artifactId().equals(s.artifactId())).findFirst()
                .orElseThrow(() -> new Denied(403, "交付物未授权")).result.output;
    }

    private Work context(Step step, Request request, List<Batch> history) {
        var turns = new ArrayDeque<Turn>();
        int budget = 16000;
        String draft = null;
        for (var batch : history.reversed()) {
            for (var prior : batch.steps) {
                if (!prior.session.equals(step.session) || prior.result == null
                        || !prior.result.status.equals("succeeded")) continue;
                String text = prior.result.output;
                if (prior.version > 0 && draft == null) draft = text;
                int size = text.length() + batch.request.instruction().length();
                if (size > budget || turns.size() >= 12 || step.truncated) {
                    step.truncated = true;
                } else {
                    turns.addFirst(new Turn(batch.request.instruction(), text));
                    budget -= size;
                }
            }
        }
        String instruction = request.instruction().isBlank() ? "请按角色要求完成本次任务。" : request.instruction();
        if (step.truncated && draft != null) instruction += "\n当前稿件：\n" + draft;
        if (!step.material.isBlank()) instruction += "\n授权材料：\n" + step.material;
        return new Work(step.id, step.attemptId, step.pin, instruction, List.copyOf(turns));
    }

    private void start(Batch batch, Step step, Work work) {
        Thread task = Thread.ofVirtual().unstarted(() -> {
            boolean acquired = false;
            Result result = Result.failure();
            try {
                synchronized (this) {
                    while (true) {
                        if (closing || Thread.currentThread().isInterrupted()) throw new InterruptedException();
                        var app = directory.get().applications().stream().filter(a -> a.id().equals(batch.app))
                                .findFirst().orElseThrow(() -> new Denied(403, "应用未授权"));
                        if (!allowed(app, subject(app, batch.request)).contains(step.id))
                            throw new Denied(403, "运行未授权");
                        if (inUse.getOrDefault(batch.app, 0) < app.quota()) break;
                        wait();
                    }
                    inUse.merge(batch.app, 1, Integer::sum);
                    acquired = true;
                    step.startedAt = now();
                    save(batch);
                }
                result = runner.run(work);
            } catch (Denied denied) {
                if (!acquired) result = new Result("failed", "", 0, null, Map.of("code", "access_denied",
                        "message", "无法确认当前授权，未开始执行", "retryable", false));
            } catch (InterruptedException cancelled) {
                Thread.currentThread().interrupt();
            } catch (IOException | RuntimeException failure) {
                // Upstream errors may contain sensitive inputs.
            } finally {
                synchronized (this) {
                    if (acquired) inUse.merge(batch.app, -1, Integer::sum);
                    active.remove(step.id);
                    try { finish(batch, step, result); }
                    catch (IOException failed) { fault = failed; }
                    notifyAll();
                }
            }
        });
        active.put(step.id, task);
        task.start();
    }

    private void finish(Batch batch, Step step, Result result) throws IOException {
        step.finishedAt = now();
        step.result = result;
        if (result.status.equals("succeeded") && !batch.request.intent().equals("ask")) {
            step.version = 1 + batches.values().stream().flatMap(b -> b.steps.stream())
                    .filter(s -> s.session.equals(step.session)).mapToInt(s -> s.version).max().orElse(0);
        }
        save(batch);
    }

    synchronized boolean idle() { return active.isEmpty(); }

    synchronized void shutdown() {
        closing = true;
        active.values().forEach(Thread::interrupt);
        notifyAll();
    }

    record View(String runId, String attemptId, String node, String sessionId, String status,
                String agentId, int agentVersion, String environmentId, int environmentVersion,
                String provider, String revision, String inputArtifact, String artifactId, int version,
                boolean truncated, Result result) {}

    synchronized List<View> read(App app, String id) throws IOException {
        if (fault != null) throw fault;
        var batch = batches.get(id);
        if (batch == null || !visible(app, batch))
            throw new Denied(404, "未找到运行");
        return batch.steps.stream().map(s -> new View(s.id, s.attemptId, s.node, s.session, s.state(),
                s.pin.agentId, s.pin.agentVersion, s.pin.environmentId, s.pin.environmentVersion, s.provider,
                s.revision, s.inputArtifact, s.artifactId(), s.version, s.truncated, s.result)).toList();
    }
}
