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
    record Run(String id, String action, String role, String status, int inputVersion,
               String instruction, long pid, String startedAt, String finishedAt, String output,
               @JsonInclude(JsonInclude.Include.NON_EMPTY) String inputText) {
        Run {
            if (inputText == null) inputText = "";
        }

        Run finish(long worker, String end, String message, Worker.Result result) {
            return new Run(id, action, role, result == null ? "failed" : "succeeded",
                    inputVersion, instruction, worker, startedAt, end,
                    result == null ? message : result.output(), result == null ? "" : result.inputText());
        }
    }

    record Snapshot(String caseId, int version, String feedback, int approved, List<Draft> drafts, List<Run> runs) {
        Snapshot {
            drafts = List.copyOf(drafts);
            runs = List.copyOf(runs);
            if (version != drafts.size() || version > 2) throw new IllegalArgumentException("Invalid case");
        }

        boolean busy() {
            return !runs.isEmpty() && runs.getLast().status().equals("running");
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

        Worker.Input input(String action, int v) {
            if (busy() || v != version) return null;
            String text = v == 0 ? null : drafts.get(v - 1).text();
            return switch (action) {
                case "draft" -> v == 0
                        ? new Worker.Input(action, v, null, "客服按筛选条件导出本人可见的订单，不含手机号。", null) : null;
                case "ask" -> v == 1 && feedback.isEmpty()
                        ? new Worker.Input(action, v, text, "能否增加手机号？", null) : null;
                case "revise" -> v == 1 && !feedback.isEmpty()
                        ? new Worker.Input(action, v, text, "每次最多 500 条", feedback) : null;
                case "design" -> v == 2 && approved == v
                        ? new Worker.Input(action, v, text, null, null) : null;
                default -> null;
            };
        }
    }

    private final Path path;
    private Snapshot current;
    private boolean failed;

    Demo(Path dir) throws IOException {
        path = dir.resolve("case.json");
        current = Files.notExists(path) ? new Snapshot(null, 0, "", 0, List.of(), List.of())
                : JSON.readValue(path.toFile(), Snapshot.class);
        // Upgrade legacy snapshots once, including empty cases, before serving any page.
        if (current.caseId() == null || current.caseId().isBlank()) {
            save(new Snapshot(UUID.randomUUID().toString(), current.version(), current.feedback(),
                    current.approved(), current.drafts(), current.runs()));
        }
        if (current.busy()) {
            var interrupted = current.runs().getLast().finish(0, "", "运行中断，结果未确认。", null);
            save(current.complete(interrupted));
        }
    }

    private void save(Snapshot next) throws IOException {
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

    synchronized Reply request(String method, String path, String action, int version,
                               String caseId) throws IOException {
        if (failed) return error(503, "保存失败，请检查数据目录并重启");
        if (method.equals("GET")) {
            if (path.equals("/api/case")) return new Reply(200, current);
            for (Run run : current.runs()) {
                if (path.equals("/runs/" + run.id())) return new Reply(200, run);
            }
        } else if (method.equals("POST")) {
            if (!current.caseId().equals(caseId)) return error(409, "案例已切换，请刷新进度并重新核对稿件");
            if (path.equals("/api/review")) return review(action, version);
            if (path.equals("/runs")) return submit(action, version);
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
        Worker.Input input = current.input(action, version);
        if (input == null) return CONFLICT;
        var history = new ArrayList<>(current.runs());
        var run = new Run("run-" + (history.size() + 1), action,
                action.equals("design") ? "designer" : "analyst", "running", version,
                input.instruction() == null ? "" : input.instruction(), 0, Instant.now().toString(), "", "", "");
        history.add(run);
        save(new Snapshot(current.caseId(), version, current.feedback(), current.approved(), current.drafts(), history));
        Thread.startVirtualThread(() -> execute(input, run));
        return new Reply(202, run);
    }

    private void execute(Worker.Input input, Run run) {
        Worker.Execution execution;
        try {
            execution = Worker.execute(input);
        } catch (IOException failure) {
            execution = new Worker.Execution(0, null);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            execution = new Worker.Execution(0, null);
        }
        var completed = run.finish(execution.pid(), Instant.now().toString(),
                "本地执行失败，结果未确认。", execution.result());
        synchronized (this) {
            try {
                save(current.complete(completed));
            } catch (IOException failure) {
                failed = true;
            }
        }
    }
}
