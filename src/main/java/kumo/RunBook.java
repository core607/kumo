package kumo;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;
import static kumo.Access.*;

/** Single-writer store. One atomic snapshot covers every child of a submission. */
final class RunBook implements BusinessLedger {
    record Pin(String agentId, int agentVersion, String environmentId, int environmentVersion,
               int timeoutSeconds, String model, String guidance, List<Capabilities.Skill> skills,
               List<String> mcpTools, @com.fasterxml.jackson.annotation.JsonIgnore String skillText,
               WorkerDispatch.Target target) {
        Pin {
            skillText = Objects.requireNonNullElse(skillText, "");
            skills = skills == null ? List.of() : List.copyOf(skills);
            mcpTools = mcpTools == null ? List.of() : List.copyOf(mcpTools);
        }
        Pin(String agent, int version, String env, int revision, int timeout, String model, String guidance) {
            this(agent, version, env, revision, timeout, model, guidance, List.of(), List.of(), "", null);
        }
        boolean needsGrant() { return !skills.isEmpty() || !mcpTools.isEmpty(); }
    }
    record Turn(String instruction, String output) {}
    record Work(String runId, String attemptId, Pin pin, String instruction, List<Turn> history) {}
    record Result(String status, String output, long pid, Object usage, Object diagnostic,
                  @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                  Execution.Dispatch dispatch) {
        Result(String status, String output, long pid, Object usage, Object diagnostic) {
            this(status, output, pid, usage, diagnostic, null);
        }

        static Result from(Execution.Outcome outcome) {
            return new Result(outcome.status(), outcome.output(), outcome.pid(), outcome.usage(), outcome.diagnostic(),
                    outcome.dispatch());
        }
        Result forCaller() { return dispatch == null ? this : new Result(status, output, pid, usage, diagnostic); }
        static Result failure() { return from(new Execution.Outcome(0, "failed", Execution.Diagnostic.failure("unknown"))); }
    }
    interface Progress {
        boolean admitted();
        void stage(String value);
        void pid(long pid);
    }
    interface Runner {
        Result run(Work work, Progress progress);
        String provider();
        String location();
        default void recover(Pin pin, String id, String attemptId) throws IOException { recover(id, attemptId); }
        default void recover(String id, String attemptId) throws IOException {
            throw new IOException("Restore original Kubernetes deployment");
        }
    }

    record Batch(long sequence, String id, String app, String key, Request request, List<Step> steps) {}
    static final class Step {
        public String id = uuid(), attemptId = uuid(), createdAt = now(), startedAt, finishedAt;
        public String generation, appName, projectName, nodeName;
        public String node, title, revision, session, inputArtifact, material, provider, location, stage, sourceNode;
        public long pid;
        public boolean cancelling;
        public Pin pin;
        public int version;
        public boolean truncated;
        public Result result;
        String state() {
            if (result != null) return result.status;
            return cancelling ? "cancelling" : startedAt == null ? "queued" : "running";
        }
        String artifactId() { return version > 0 ? id : null; }
    }

    private static String uuid() { return UUID.randomUUID().toString(); }
    private static String now() { return Instant.now().toString(); }
    private final Map<String, Batch> batches = new LinkedHashMap<>();
    private final Map<String, Thread> active = new HashMap<>();
    private final Map<String, Integer> inUse = new HashMap<>();
    private final Runner runner;
    private final Path root;
    private boolean closing;
    private IOException fault;

    private final java.util.function.Supplier<Directory> live;
    RunBook(Path data, Runner runner) throws IOException { this(data, null, runner); }

    RunBook(Path data, java.util.function.Supplier<Directory> live, Runner runner) throws IOException {
        this.live = live;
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
                // Older records only persisted the artifact reference. Recover its node from the same subject.
                if (step.inputArtifact != null && step.sourceNode == null) {
                    step.sourceNode = subject(batch.app, batch.request).stream().flatMap(b -> b.steps.stream())
                            .filter(s -> step.inputArtifact.equals(s.artifactId())).map(s -> s.node).findFirst().orElse(null);
                }
                if (step.result != null && !("cleanup_pending".equals(step.state()) && "kubernetes".equals(step.location))) continue;
                if (step.startedAt != null && "kubernetes".equals(step.location)) runner.recover(step.pin, step.id, step.attemptId);
                var outcome = step.cancelling && step.startedAt == null ? Execution.Outcome.cancelled()
                        : Execution.Outcome.recovered(step.state(), step.location);
                step.result = Result.from(outcome);
                save(batch);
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

    private List<Batch> subject(String app, Request request) {
        return batches.values().stream().filter(b -> b.app.equals(app)
                && b.request.projectId().equals(request.projectId())
                && b.request.requirementId().equals(request.requirementId())).toList();
    }

    // Revoking a source or an earlier turn also hides results derived from it.
    private static Set<String> visibleSteps(App app, List<Batch> history) {
        var visible = new HashSet<String>();
        var blocked = new HashSet<String>();
        for (var batch : history) for (var step : batch.steps) {
            if (!allowed(app, batch, step) || blocked.contains(step.session)
                    || step.inputArtifact != null && !visible.contains(step.inputArtifact)) {
                blocked.add(step.session);
            } else visible.add(step.id);
        }
        return visible;
    }

    private boolean visible(App app, Batch batch) {
        if (!app.id().equals(batch.app)) return false;
        var ids = visibleSteps(app, subject(app.id(), batch.request));
        return batch.steps.stream().allMatch(step -> ids.contains(step.id));
    }

    private String replay(App app, String key, Request request) {
        for (var batch : batches.values()) {
            if (batch.app.equals(app.id()) && batch.key.equals(key)
                    && batch.request.projectId().equals(request.projectId())) {
                if (!visible(app, batch)) throw new Denied(403, "任务授权已变更");
                if (!batch.request.equals(request)) throw new Denied(409, "请求标识已用于其他内容");
                return batch.id;
            }
        }
        return null;
    }

    public String submit(App app, String key, Request request, Directory directory) throws IOException {
        synchronized (this) {
            if (!app.enabled() || !directory.applications().contains(app)) throw new Denied(403, "应用已停用或已变更");
            String prior = replay(app, key, request);
            if (prior != null) return prior;
        }
        // Resolve outside the state lock. Recheck identity and idempotency before dispatch.
        var targets = directory.resolve(app, request);
        synchronized (this) {
            if ((live != null && !directory.equals(live.get())) || !directory.applications().contains(app)) throw new Denied(409, "接入配置已更新");
            String prior = replay(app, key, request);
            if (prior != null) return prior;
            if (closing || fault != null) throw new IOException();
            var prepared = prepare(app, request, directory, runner, targets, subject(app.id(), request));
            var steps = prepared.steps();
            var work = prepared.work();
            var batch = new Batch(batches.size() + 1L, uuid(), app.id(), key, request, steps);
            save(batch);
            batches.put(batch.id, batch);
            for (int i = 0; i < steps.size(); i++) start(directory, batch, steps.get(i), work.get(i));
            return batch.id;
        }
    }

    record Prepared(List<Step> steps, List<Work> work) {}

    static Prepared prepare(App app, Request request, Directory directory, Runner runner,
                            List<Target> targets, List<Batch> history) {
        require(!targets.isEmpty() && targets.size() <= 16);
        if (!SystemCatalog.generation(app).isEmpty() && history.stream().flatMap(b -> b.steps.stream())
                .anyMatch(s -> s.result == null || s.state().equals("cleanup_pending")))
            throw new Denied(409, "该业务已有未结束的任务");
        var steps = new ArrayList<Step>();
        var work = new ArrayList<Work>();
        var nodes = new HashSet<String>();
        var visible = visibleSteps(app, history);
        for (Target target : targets) {
            require(nodes.add(target.node()) && (request.node() == null || request.node().equals(target.node())));
            var route = app.route(request.projectId(), target.node());
            var step = new Step();
            step.node = target.node();
            step.title = target.title();
            step.revision = target.revision();
            step.pin = directory.bind(app, route);
            var placement = step.pin.target();
            step.provider = placement == null ? runner.provider() : placement.provider();
            step.location = placement == null ? runner.location() : placement.location();
            step.generation = SystemCatalog.generation(app);
            step.appName = directory.appName(app.id());
            var label = directory.label(app.id(), request.projectId(), step.node);
            if (label != null) {
                step.projectName = label.projectName();
                step.nodeName = label.nodeName();
            }
            step.sourceNode = route.source();
            if (!route.allowCapabilities() && step.pin.needsGrant()) throw new Denied(403, "节点未授权 Skill 或 MCP");
            step.inputArtifact = target.artifactId();
            if (step.inputArtifact != null && !visible.contains(step.inputArtifact)) throw new Denied(403, "交付物未授权");
            step.material = material(app, target, route, history);
            var priorSteps = history.stream().flatMap(b -> b.steps.stream())
                    .filter(s -> s.node.equals(step.node)).toList();
            Step last = priorSteps.isEmpty() ? null : priorSteps.getLast();
            boolean resume = !request.restart() && last != null && last.pin.agentId.equals(step.pin.agentId)
                    && priorSteps.stream()
                    .filter(s -> s.session.equals(last.session)).allMatch(s -> visible.contains(s.id));
            if (resume && (last.result == null || last.state().equals("cleanup_pending")))
                throw new Denied(409, "该会话已有未完成任务");
            step.session = resume ? last.session : uuid();
            work.add(context(step, request, history));
            steps.add(step);
        }
        return new Prepared(steps, work);
    }

    private static boolean allowed(Route route, Step step) {
        // The grant belongs to the node. A role change affects future bindings and conversation reuse only.
        if (!route.node().equals(step.node) || !route.allowCapabilities() && step.pin.needsGrant()) return false;
        if (step.inputArtifact != null) return route.source() != null && route.source().equals(step.sourceNode);
        return step.material == null || step.material.isEmpty() || route.allowMaterial();
    }

    private static boolean allowed(App app, Batch batch, Step step) {
        return app.enabled() && app.id().equals(batch.app) && app.routes().stream()
                .anyMatch(r -> r.projectId().equals(batch.request.projectId()) && allowed(r, step));
    }

    static boolean allowed(App app, Batch batch) {
        return batch.steps.stream().allMatch(step -> allowed(app, batch, step));
    }

    private static String material(App app, Target target, Route route, List<Batch> history) {
        if (target.artifactId() == null) return target.material();
        return history.stream().filter(batch -> allowed(app, batch)).flatMap(b -> b.steps.stream()).filter(s -> ("*".equals(route.source()) || s.node.equals(route.source()))
                && target.artifactId().equals(s.artifactId())).findFirst()
                .orElseThrow(() -> new Denied(403, "交付物未授权")).result.output;
    }

    private static Work context(Step step, Request request, List<Batch> history) {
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

    static App grant(Directory directory, Batch batch, Step step) {
        return directory.applications().stream().filter(a -> allowed(a, batch, step)
                && (step.generation == null || step.generation.equals(SystemCatalog.generation(a)))).findFirst().orElse(null);
    }

    private App currentGrant(Directory directory, Batch batch, Step step) {
        try {
            var app = grant(live == null ? directory : live.get(), batch, step);
            return app != null && visibleSteps(app, subject(app.id(), batch.request)).contains(step.id) ? app : null;
        } catch (Denied invalidCatalog) { return null; }
    }

    private Progress progress(Directory directory, Batch batch, Step step) {
        return new Progress() {
            public boolean admitted() {
                synchronized (RunBook.this) {
                    if (!step.state().equals("queued") || closing || fault != null || currentGrant(directory, batch, step) == null)
                        return false;
                    step.startedAt = now();
                    try { save(batch); return true; }
                    catch (IOException failure) { fault = failure; return false; }
                }
            }
            public void stage(String value) { update(value, 0); }
            public void pid(long pid) { update(null, pid); }
            private void update(String value, long pid) {
                synchronized (RunBook.this) {
                    if (!"running".equals(step.state()) || fault != null) return;
                    if (value != null) step.stage = value;
                    if (pid > 0) step.pid = pid;
                    try { save(batch); }
                    catch (IOException failure) { fault = failure; }
                }
            }
        };
    }

    private void start(Directory directory, Batch batch, Step step, Work work) {
        Thread task = Thread.ofVirtual().unstarted(() -> {
            boolean acquired = false;
            Result result = Result.failure();
            try {
                synchronized (this) {
                    while (true) {
                        App app = currentGrant(directory, batch, step);
                        if (closing || step.cancelling || app == null || Thread.currentThread().isInterrupted())
                            throw new InterruptedException();
                        if (inUse.getOrDefault(batch.app, 0) < app.quota()) break;
                        wait();
                    }
                    inUse.merge(batch.app, 1, Integer::sum);
                    acquired = true;
                }
                result = runner.run(work, progress(directory, batch, step));
            } catch (InterruptedException cancelled) {
                result = Result.from(Execution.Outcome.cancelled());
            } catch (RuntimeException failure) {
                // Upstream errors may contain sensitive inputs.
            } finally {
                synchronized (this) {
                    // Interrupted file operations must not prevent saving a cancellation.
                    Thread.interrupted();
                    if (acquired) inUse.merge(batch.app, -1, Integer::sum);
                    active.remove(step.id);
                    if (!result.status.equals("cleanup_pending")) {
                        if (live != null && !step.cancelling && currentGrant(directory, batch, step) == null)
                            result = Result.failure();
                        else if (step.cancelling || currentGrant(directory, batch, step) == null)
                            result = Result.from(Execution.Outcome.cancelled().withDispatch(result.dispatch));
                        else if (closing)
                            result = Result.from(Execution.Outcome.recovered("running", step.location).withDispatch(result.dispatch));
                    }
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
        if (!closing && !"cleanup_pending".equals(result.status)) step.finishedAt = now();
        step.result = result;
        if (result.status.equals("succeeded") && !batch.request.intent().equals("ask")) {
            step.version = 1 + batches.values().stream().flatMap(b -> b.steps.stream())
                    .filter(s -> s.session.equals(step.session)).mapToInt(s -> s.version).max().orElse(0);
        }
        save(batch);
    }

    synchronized boolean idle() { return active.isEmpty(); }

    public void shutdown() {
        List<Thread> tasks;
        synchronized (this) {
            closing = true;
            tasks = List.copyOf(active.values());
            tasks.forEach(Thread::interrupt);
            notifyAll();
        }
        long deadline = System.nanoTime() + 2_500_000_000L;
        for (Thread task : tasks) {
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) break;
            try { task.join(java.time.Duration.ofNanos(remaining)); }
            catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); break; }
        }
    }

    public synchronized List<Map<String,Object>> summaries() throws IOException {
        if (fault != null) throw fault;
        return batches.values().stream().flatMap(b -> b.steps.stream().map(s -> BusinessRun.project(b, s, false))).toList();
    }

    private Step find(Batch batch, String id) {
        return batch == null ? null : batch.steps.stream().filter(s -> s.id.equals(id)).findFirst().orElse(null);
    }

    public synchronized Map<String,Object> detail(String batchId, String id) throws IOException {
        if (fault != null) throw fault;
        Batch batch = batches.get(batchId);
        Step step = find(batch, id);
        return step == null ? null : BusinessRun.project(batch, step, true);
    }

    private void stop(Batch batch, Step step) throws IOException {
        step.cancelling = true;
        try { save(batch); }
        catch (IOException failure) { fault = failure; throw failure; }
        finally { active.get(step.id).interrupt(); }
    }

    public synchronized void revoke(Directory directory) throws IOException {
        for (var batch : batches.values()) {
            for (var step : batch.steps) {
                if (!step.cancelling && active.containsKey(step.id) && currentGrant(directory, batch, step) == null)
                    stop(batch, step);
            }
        }
        notifyAll();
    }

    public synchronized Map<String,Object> cancel(String batchId, String id) throws IOException {
        Batch batch = batches.get(batchId);
        Step step = find(batch, id);
        if (step == null) return null;
        if (step.result != null || step.cancelling || !active.containsKey(step.id))
            throw new Denied(409, "任务状态已变化，请刷新后重试");
        stop(batch, step);
        return Map.of("caseId", batchId, "id", id, "status", step.state());
    }

    record View(String runId, String attemptId, String node, String sessionId, String status,
                String agentId, int agentVersion, String environmentId, int environmentVersion,
                String provider, String revision, String inputArtifact, String artifactId, int version,
                boolean truncated, Result result) {}

    public synchronized List<View> read(App app, String id) throws IOException {
        if (fault != null) throw fault;
        var batch = batches.get(id);
        if (batch == null || !visible(app, batch)) throw new Denied(404, "未找到运行");
        return project(app, batch);
    }

    static List<View> project(App app, Batch batch) {
        if (batch == null || !allowed(app, batch))
            throw new Denied(404, "未找到运行");
        return batch.steps.stream().map(s -> new View(s.id, s.attemptId, s.node, s.session, s.state(),
                s.pin.agentId, s.pin.agentVersion, s.pin.environmentId, s.pin.environmentVersion, s.provider,
                s.revision, s.inputArtifact, s.artifactId(), s.version, s.truncated,
                s.result == null ? null : s.result.forCaller())).toList();
    }
}
