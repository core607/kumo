package kumo;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.*;

/** Direct text calls have no business ledger. Each session can have only one unfinished request. */
final class Invocations {
    record Request(String instanceId, String agentId, int agentVersion, int environmentVersion,
                   String instruction, String requestId, String sessionId) {}
    private record Entry(Request request, String sessionId, Demo.Run run) {
        boolean active() {
            return Set.of("queued", "running", "cancelling", "cleanup_pending").contains(run.status());
        }
        Map<String,Object> view(boolean detail) {
            return RunIndex.project(run, sessionId, sessionId, sessionId, detail);
        }
    }
    private final Map<String,Entry> entries = new LinkedHashMap<>();
    private final Map<String,Thread> jobs = new HashMap<>();
    private final Path dir;
    private final Execution execution;
    private final Registry registry;
    private boolean stopped;

    Invocations(Path root, Execution execution, Registry registry) throws IOException {
        this.execution = execution;
        this.registry = registry;
        dir = Files.createDirectories(root.resolve("invocations"));
        var json = new ObjectMapper();
        try (var files = Files.list(dir)) {
            for (var path : files.filter(p -> p.toString().endsWith(".json")).toList()) {
                var e = json.readValue(path.toFile(), Entry.class);
                var run = e.run();
                if (!path.equals(file(e.request()))) throw new IOException("Invalid invocation file");
                if (e.active() && !("cleanup_pending".equals(run.status()) && !"kubernetes".equals(run.location()))) {
                    if ("kubernetes".equals(run.location()) && !"queued".equals(run.status())) {
                        if (!(execution.transport() instanceof JobTransport jobs)) throw new IOException("Restore original deployment");
                        try { jobs.recover(run.id(), run.attemptId()); }
                        catch (InterruptedException ex) { Thread.currentThread().interrupt(); throw new IOException(ex); }
                    }
                    save(e, run.finish(Execution.Outcome.recovered(run.status(), run.location()), ""));
                } else entries.put(e.request().requestId(), e);
            }
        }
    }

    private Path file(Request req) { return dir.resolve(UUID.fromString(req.requestId()) + ".json"); }

    private Entry save(Entry entry, Demo.Run run) throws IOException {
        var next = new Entry(entry.request(), entry.sessionId(), run);
        Registry.save(file(next.request()), next);
        entries.put(next.request().requestId(), next);
        return next;
    }

    synchronized List<Map<String,Object>> runs() {
        return entries.values().stream().map(e -> e.view(false)).toList();
    }

    private Entry find(String session, String run) {
        return entries.values().stream().filter(e -> e.sessionId().equals(session) && e.run().id().equals(run))
                .findFirst().orElse(null);
    }

    synchronized Map<String,Object> detail(String session, String id) {
        var entry = find(session, id);
        return entry == null ? null : entry.view(true);
    }

    private List<Attempt.Turn> history(Request request) {
        if (request.sessionId() == null) return List.of();
        var prior = entries.values().stream().filter(e -> e.sessionId().equals(request.sessionId()))
                .map(Entry::run).sorted(Comparator.comparing(r -> Instant.parse(r.startedAt()))).toList();
        if (prior.isEmpty() || !prior.getFirst().role().equals(request.agentId()))
            throw new Registry.Conflict("会话不存在或不属于当前 Agent");
        if (jobs.containsKey(request.sessionId()) || "cleanup_pending".equals(prior.getLast().status()))
            throw new Registry.Conflict("当前会话还有未结束的任务");
        var turns = new ArrayList<Attempt.Turn>();
        int remaining = 24000;
        for (var run : prior.reversed()) {
            if (!run.status().equals("succeeded")) continue;
            remaining -= run.instruction().length() + run.output().length();
            if (turns.size() == 12 || remaining < 0) break;
            turns.addFirst(new Attempt.Turn(run.instruction(), run.output()));
        }
        return turns;
    }

    synchronized Demo.Reply start(Request request) throws IOException {
        if (stopped) throw new IOException("Service unavailable");
        if (!UUID.fromString(request.requestId()).toString().equals(request.requestId())
                || request.instruction().isBlank() || request.instruction().length() > 2000) throw new IllegalArgumentException();
        var old = entries.get(request.requestId());
        if (old != null) {
            if (!old.request().equals(request)) throw new Registry.Conflict("请求标识已用于不同输入");
            return new Demo.Reply(200, old.view(false));
        }
        var binding = registry.bindConfirmed(request.agentId(), request.instanceId());
        var pin = binding.pin();
        if (pin.agentVersion() != request.agentVersion() || pin.environmentVersion() != request.environmentVersion())
            throw new Registry.Conflict("执行配置已更新，请重新确认版本");
        var input = new Attempt(1, UUID.randomUUID().toString(), UUID.randomUUID().toString(),
                request.agentId(), "invoke", 0, request.instruction(), null, null, history(request)).bind(binding);
        String session = request.sessionId() == null ? UUID.randomUUID().toString() : request.sessionId();
        var run = new Demo.Run(input.runId(), input.attemptId(), pin.location(execution), pin.provider(execution), "",
                "invoke", request.agentId(), "queued", 0, input.instruction(), 0, Instant.now().toString(),
                "", "", "", null, pin, null);
        var entry = save(new Entry(request, session, run), run);
        jobs.put(session, Thread.startVirtualThread(() -> execute(entry, input)));
        return new Demo.Reply(202, entry.view(false));
    }

    synchronized Demo.Reply cancel(String session, String id) throws IOException {
        var entry = find(session, id);
        if (entry == null) return null;
        if (stopped || !Set.of("running", "queued").contains(entry.run().status()))
            throw new Registry.Conflict("任务状态已变化，请刷新");
        var run = entry.run();
        var next = save(entry, run.progress("cancelling", run.stage(), run.pid()));
        jobs.get(session).interrupt();
        return new Demo.Reply(202, next.view(false));
    }

    private synchronized void progress(Entry entry, String stage, long pid) {
        var run = entries.get(entry.request().requestId()).run();
        if (!"running".equals(run.status()) || stopped) return;
        try { save(entry, run.progress("running", stage == null ? run.stage() : stage, pid == 0 ? run.pid() : pid)); }
        catch (IOException ex) { stopped = true; }
    }

    private void execute(Entry entry, Attempt input) {
        String key = entry.request().requestId();
        try {
            var result = registry.execute(entry.run().pin().target(), execution, input.mcpTools(), worker -> {
                synchronized (this) {
                    if (stopped || !"queued".equals(entries.get(key).run().status())) return Execution.Outcome.cancelled();
                    try { save(entry, entry.run().progress("running", "", 0)); }
                    catch (IOException ex) { stopped = true; return Execution.Outcome.cancelled(); }
                }
                return worker.run(input, stage -> progress(entry, stage, 0), pid -> progress(entry, null, pid));
            });
            synchronized (this) {
                Thread.interrupted();
                var run = entries.get(key).run();
                boolean pending = result.status().equals("cleanup_pending");
                var terminal = !pending && run.status().equals("cancelling")
                        ? Execution.Outcome.cancelled().withDispatch(result.dispatch()) : result;
                save(entry, run.finish(terminal, pending ? "" : Instant.now().toString()));
            }
        } catch (IOException ex) {
            synchronized (this) { stopped = true; }
        } finally {
            synchronized (this) { jobs.remove(entry.sessionId(), Thread.currentThread()); }
        }
    }

    void shutdown() {
        List<Thread> running;
        synchronized (this) { stopped = true; running = List.copyOf(jobs.values()); }
        running.forEach(Thread::interrupt);
        for (var thread : running) {
            try { thread.join(2500); }
            catch (InterruptedException ex) { Thread.currentThread().interrupt(); break; }
        }
    }
}
