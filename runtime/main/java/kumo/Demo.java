package kumo;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static java.nio.file.StandardCopyOption.REPLACE_EXISTING;
import static java.nio.file.StandardOpenOption.WRITE;

/** One disposable business case. The HTTP layer can safely serialize an older snapshot. */
final class Demo {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Reply CONFLICT = error(409, "当前步骤或版本不匹配，请刷新进度");

    record Reply(int status, Object body) {}
    record Draft(int version, String text) {}
    record Run(String id, String attemptId, String location, String provider, String stage,
               String action, String role, String status, int inputVersion,
               String instruction, long pid, String startedAt, String finishedAt, String output,
               @JsonInclude(JsonInclude.Include.NON_EMPTY) String inputText, Attempt.Usage usage,
               @JsonInclude(JsonInclude.Include.NON_NULL) Registry.Pin pin,
               @JsonInclude(JsonInclude.Include.NON_NULL) Execution.Diagnostic diagnostic,
               @JsonInclude(JsonInclude.Include.NON_NULL) Execution.Dispatch dispatch) {
        Run(String id, String attemptId, String location, String provider, String stage, String action,
            String role, String status, int inputVersion, String instruction, long pid, String startedAt,
            String finishedAt, String output, String inputText, Attempt.Usage usage, Registry.Pin pin,
            Execution.Diagnostic diagnostic) {
            this(id, attemptId, location, provider, stage, action, role, status, inputVersion, instruction,
                    pid, startedAt, finishedAt, output, inputText, usage, pin, diagnostic, null);
        }

        Run {
            if (inputText == null) inputText = "";
            if (!"succeeded".equals(status)) usage = null;
        }

        Run progress(String nextStatus, String value, long process) {
            return new Run(id, attemptId, location, provider, value, action, role, nextStatus, inputVersion,
                    instruction, process, startedAt, finishedAt, output, inputText, null, pin, null, dispatch);
        }

        Run finish(Execution.Outcome result, String end) {
            return new Run(id, attemptId, location, provider, stage, action, role, result.status(),
                    inputVersion, instruction, result.pid() == 0 ? pid : result.pid(), startedAt, end,
                    result.output(), inputText, result.usage(), pin, result.diagnostic(),
                    result.dispatch() == null ? dispatch : result.dispatch());
        }
    }

    record Snapshot(String caseId, int version, String feedback, int approved, List<Draft> drafts, List<Run> runs) {
        Snapshot {
            drafts = List.copyOf(drafts);
            runs = List.copyOf(runs);
            if (version != drafts.size() || version > 2) throw new IllegalArgumentException("Invalid case");
        }

        boolean busy() {
            return !runs.isEmpty() && switch (runs.getLast().status()) {
                case "running", "cancelling", "cleanup_pending" -> true;
                default -> false;
            };
        }

        Snapshot complete(Run run) {
            var history = new ArrayList<>(runs);
            history.set(history.size() - 1, run);
            var versions = new ArrayList<>(drafts);
            if (run.status().equals("succeeded") && (run.action().equals("draft") || run.action().equals("revise"))) {
                versions.add(new Draft(version + 1, run.output()));
            }
            return new Snapshot(caseId, versions.size(), feedback, approved, versions, history);
        }

        Attempt input(String action, int v) {
            if (busy() || v != version) return null;
            String text = v == 0 ? null : drafts.get(v - 1).text();
            String instruction = switch (action) {
                case "draft" -> v == 0 ? "客服按筛选条件导出本人可见的订单，不含手机号。" : null;
                case "ask" -> v == 1 && feedback.isEmpty() ? "能否增加手机号？" : null;
                case "revise" -> v == 1 && !feedback.isEmpty() ? "每次最多 500 条" : null;
                case "design" -> v == 2 && approved == v ? "" : null;
                default -> null;
            };
            if (instruction == null) return null;
            var history = action.equals("revise") ? runs.stream()
                    .filter(r -> r.action().equals("ask") && r.status().equals("succeeded"))
                    .map(r -> new Attempt.Turn(r.instruction(), r.output())).toList() : List.<Attempt.Turn>of();
            return new Attempt(1, "run-" + (runs.size() + 1), UUID.randomUUID().toString(),
                    action.equals("design") ? "designer" : "analyst", action, v, instruction,
                    text, action.equals("revise") ? feedback : null, history);
        }
    }

    private final Path path;
    private final Execution execution;
    private final Registry registry;
    private final ExampleAccess host;
    private final MysqlDemo shared;
    private Snapshot current;
    private boolean failed;
    private boolean stopping;
    private Thread task;

    Demo(Path dir) throws IOException {
        this(dir, Execution.offline());
    }

    Demo(Path dir, Execution execution) throws IOException {
        this(dir, execution, new Registry(dir, execution));
    }

    Demo(Path dir, Execution execution, Registry registry) throws IOException {
        this(dir, execution, registry, null);
    }

    Demo(Path dir, Execution execution, Registry registry, ExampleAccess host) throws IOException {
        this(dir, execution, registry, host, null);
    }

    Demo(Path dir, Execution execution, Registry registry, ExampleAccess host, MysqlDemo shared) throws IOException {
        this.host = host;
        this.shared = shared;
        this.execution = execution;
        this.registry = registry;
        path = dir.resolve("case.json");
        if (shared != null) {
            current = shared.load();
            if (current.runs().isEmpty() && current.version() == 0) shared.initialize(current);
            return;
        }
        current = Files.notExists(path) ? new Snapshot(null, 0, "", 0, List.of(), List.of())
                : JSON.readValue(path.toFile(), Snapshot.class);
        // Upgrade legacy snapshots once, including empty cases, before serving any page.
        if (current.caseId() == null || current.caseId().isBlank()) {
            save(new Snapshot(UUID.randomUUID().toString(), current.version(), current.feedback(),
                    current.approved(), current.drafts(), current.runs()));
        }
        if (current.busy()) {
            var last = current.runs().getLast();
            if (last.status().equals("cleanup_pending") && !"kubernetes".equals(last.location())) return;
            if ("kubernetes".equals(last.location())) {
                if (registry.workers != null) {
                    registry.workers.recover(last.pin() == null ? null : last.pin().target(), last.id(), last.attemptId());
                } else if (!(execution.transport() instanceof JobTransport jobs)) {
                    throw new IOException("Resume this snapshot with the original Kubernetes deployment");
                } else try {
                    jobs.recover(last.id(), last.attemptId());
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IOException("Recovery interrupted", interrupted);
                }
            }
            var interrupted = last.finish(Execution.Outcome.recovered(last.status(), last.location()), "");
            save(current.complete(interrupted));
        }
    }

    synchronized void refresh() throws IOException {
        if (shared != null) current = shared.load();
    }

    private void save(Snapshot next) throws IOException {
        if (shared != null) {
            shared.save(next, null, 0, false);
            current = next;
            return;
        }
        Path tmp = Files.createTempFile(path.getParent(), ".case-", ".tmp");
        try {
            Files.write(tmp, JSON.writeValueAsBytes(next));
            try (var channel = FileChannel.open(tmp, WRITE)) {
                channel.force(true);
            }
            Files.move(tmp, path, ATOMIC_MOVE, REPLACE_EXISTING);
            current = next;
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    private static Reply error(int code, String message) {
        return new Reply(code, Map.of("error", message));
    }

    synchronized Snapshot snapshot() {
        return current;
    }

    synchronized Reply request(String method, String path, String action, int version,
                               String caseId) throws IOException {
        if (failed) return error(503, "保存失败，请检查数据目录并重启");
        if (stopping) return error(503, "服务正在退出");
        if (method.equals("GET")) {
            if (path.equals("/api/case")) return new Reply(200, current);
            for (Run run : current.runs()) {
                if (path.equals("/runs/" + run.id())) return new Reply(200, run);
            }
        } else if (method.equals("POST")) {
            if (!current.caseId().equals(caseId)) return error(409, "案例已切换，请刷新进度并重新核对稿件");
            if (path.equals("/api/review")) return review(action, version);
            if (path.equals("/runs")) return submit(action, version);
            if (action.equals("cancel") && path.startsWith("/runs/") && path.endsWith("/cancel")) {
                return cancel(path, version);
            }
        }
        return error(404, "未找到记录");
    }

    private Reply review(String action, int version) throws IOException {
        if (version != current.version()) return CONFLICT;
        boolean approve = action.equals("approve") && version == 2;
        boolean revise = action.equals("return") && version == 1;
        if ((approve && current.approved() == version) || (revise && !current.feedback().isEmpty())) {
            return new Reply(200, current);
        }
        if (current.busy() || (!approve && !revise)) return CONFLICT;
        save(new Snapshot(current.caseId(), version, revise ? "去掉金额" : current.feedback(),
                approve ? version : 0, current.drafts(), current.runs()));
        return new Reply(200, current);
    }

    private Reply submit(String action, int version) throws IOException {
        for (Run run : current.runs()) {
            if (run.action().equals(action) && run.inputVersion() == version) return new Reply(200, run);
        }
        Attempt input = current.input(action, version);
        if (input == null) return CONFLICT;
        return new Reply(202, start(current, input));
    }

    private Run start(Snapshot state, Attempt input) throws IOException {
        long config = shared == null ? 0 : shared.configuration();
        var binding = host == null ? registry.bind(input.role()) : host.bind(input);
        var bound = input.bind(binding);
        var history = new ArrayList<>(state.runs());
        var run = new Run(input.runId(), input.attemptId(), binding.pin().location(execution), binding.pin().provider(execution), "queued",
                input.action(), input.role(), "running", state.version(), input.instruction(), 0, Instant.now().toString(),
                "", "", input.action().equals("design") ? input.inputText() : "", null, binding.pin(), null);
        history.add(run);
        var next = new Snapshot(state.caseId(), state.version(), state.feedback(), state.approved(), state.drafts(), history);
        if (shared == null) {
            save(next);
            task = Thread.startVirtualThread(() -> execute(bound, binding.pin()));
        } else {
            shared.save(next, bound, config, false);
            current = next;
        }
        return run;
    }

    private Reply cancel(String route, int version) throws IOException {
        if (current.runs().isEmpty()) return CONFLICT;
        var run = current.runs().getLast();
        if (!route.equals("/runs/" + run.id() + "/cancel") || version != run.inputVersion()) return CONFLICT;
        if (run.status().equals("cancelled") || run.status().equals("cancelling")) return new Reply(200, run);
        if (!run.status().equals("running")) return CONFLICT;
        return new Reply(202, stopRun(current, run));
    }

    private Run stopRun(Snapshot state, Run run) throws IOException {
        var fenced = run.progress("cancelling", run.stage(), run.pid());
        var next = state.complete(fenced);
        if (shared == null) {
            save(next);
            task.interrupt();
        } else {
            shared.save(next, null, 0, true);
            current = next;
        }
        return fenced;
    }

    void shutdown() {
        Thread active;
        synchronized (this) {
            stopping = true;
            active = task;
        }
        if (active != null && active.isAlive()) {
            active.interrupt();
            try {
                active.join(2500);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private void execute(Attempt input, Registry.Pin pin) {
        java.util.function.Function<Execution,Execution.Outcome> action = worker -> {
            progress(input, run -> run.progress(run.status(), "", 0));
            return worker.run(input,
                    stage -> progress(input, run -> run.progress(run.status(), stage, run.pid())),
                    pid -> progress(input, run -> run.progress(run.status(), run.stage(), pid)));
        };
        var outcome = registry.execute(pin.target(), execution, pin.mcpTools(), action);
        // Interrupted FileChannel operations would prevent recording the terminal state.
        synchronized (this) {
            Thread.interrupted();
            update(input, run -> outcome.status().equals("cleanup_pending") ? run.finish(outcome, "")
                    : run.finish(run.status().equals("cancelling") ? Execution.Outcome.cancelled().withDispatch(outcome.dispatch())
                            : outcome, Instant.now().toString()));
        }
    }

    private synchronized void progress(Attempt input, java.util.function.UnaryOperator<Run> change) {
        // A cancel may have interrupted the launching thread before its PID callback acquired the lock.
        if (current.runs().getLast().status().equals("running")) update(input, change);
    }

    private void update(Attempt input, java.util.function.UnaryOperator<Run> change) {
        if (failed || stopping || !current.busy()) return;
        var active = current.runs().getLast();
        if (!input.attemptId().equals(active.attemptId())) return;
        try {
            save(current.complete(change.apply(active)));
        } catch (IOException failure) {
            failed = true;
        }
    }
}
