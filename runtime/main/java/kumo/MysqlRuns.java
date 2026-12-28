package kumo;

import java.io.IOException;
import java.sql.*;
import java.time.Duration;
import java.time.ZoneOffset;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import static kumo.Access.*;
import static kumo.RunBook.*;
import static kumo.MysqlQueue.*;

/** The durable task is the source of truth. Only its current lease can publish an outcome. */
final class MysqlRuns implements BusinessLedger {
    record Embedded(Attempt input, WorkerDispatch.Target target, int timeout, boolean editable, String project, String node) {
        boolean allowed(Directory directory) {
            if (node == null) return !editable;
            var system = directory.applications().stream().filter(a -> a.id().equals(target.application())
                    && a.enabled()).findFirst().orElse(null);
            return system != null && system.routes().stream().anyMatch(route ->
                    route.projectId().equals(project) && route.node().equals(node)
                            && (route.allowCapabilities() || (input.mcpTools().isEmpty()
                            && (input.skillText() == null || input.skillText().isEmpty()))));
        }

        Attempt bound() {
            return new Attempt(input.protocol(), input.runId(), input.attemptId(), input.role(), input.action(),
                    input.inputVersion(), input.instruction(), input.inputText(), input.feedback(), input.history(),
                    input.guidance(), input.model(), input.skillText(), input.mcpTools(), timeout);
        }
    }

    record Ticket(Step step, String skills, String instruction, List<Turn> history, int nextVersion) {
        Work work(Lease lease) {
            var p = step.pin;
            var pin = new Pin(p.agentId(), p.agentVersion(), p.environmentId(), p.environmentVersion(),
                    p.timeoutSeconds(), p.model(), p.guidance(), p.skills(), p.mcpTools(), skills, p.target());
            return new Work(lease.taskId(), lease.attemptId(), pin, instruction, history);
        }
    }

    private final Connections connections;
    private final MysqlQueue queue;
    private final MysqlState state;
    private final MysqlCatalog catalog;
    private final Integrations directory;
    private final String owner = UUID.randomUUID().toString();
    private static final Duration TTL = Duration.ofSeconds(18);
    private final Set<Thread> workers = ConcurrentHashMap.newKeySet();
    private volatile boolean closing;
    private Thread dispatcher;

    MysqlRuns(Connections connections, MysqlQueue queue, MysqlState state, MysqlCatalog catalog, Integrations directory) {
        this.connections = connections;
        this.queue = queue;
        this.state = state;
        this.catalog = catalog;
        this.directory = directory;
    }

    Object usage(Object view) throws IOException {
        var result = JSON.valueToTree(view);
        try {
            for (var item : result.path("environments")) {
                var used = (com.fasterxml.jackson.databind.node.ObjectNode) item.path("used");
                var capacity = queue.capacity(item.path("id").asText());
                capacity.applications().forEach((id, value) -> {
                    if (value.used() > 0) used.put(id, value.used());
                });
            }
        } catch (SQLException unavailable) { throw new IOException("Cannot read capacity"); }
        return result;
    }

    void start() { dispatcher = Thread.startVirtualThread(this::consume); }

    private static String time(ResultSet row, String key) throws SQLException {
        var value = row.getObject(key, java.time.LocalDateTime.class);
        return value == null ? null : value.toInstant(ZoneOffset.UTC).toString();
    }

    private static List<Batch> select(Connection db, boolean content, String where, String... values)
            throws IOException, SQLException {
        // Do not fetch document bodies or prompt history for the console table.
        String projection = content
                ? "b.payload, JSON_EXTRACT(t.snapshot,'$.step') AS step,t.result"
                : "JSON_REMOVE(b.payload,'$.instruction') AS payload, "
                + "JSON_REMOVE(JSON_EXTRACT(t.snapshot,'$.step'),'$.material','$.pin.guidance') AS step,"
                + "JSON_REMOVE(t.result,'$.output') AS result";
        String sql = """
                SELECT t.seq,t.id,t.attempt,t.status,t.batch,t.app,t.created,t.started,t.finished,b.request_key,
                       JSON_EXTRACT(t.snapshot,'$.nextVersion') AS revision,
                       (SELECT kind FROM kq_event e WHERE e.task=t.id AND e.kind IN ('started','working')
                        ORDER BY e.seq DESC LIMIT 1) AS stage,
                """ + projection + " FROM kq_task t JOIN kq_batch b ON t.batch=b.id "
                + "WHERE JSON_EXTRACT(b.payload,'$.embedded') IS NULL AND " + where + " ORDER BY t.seq";
        var results = new LinkedHashMap<String,Batch>();
        try (var query = db.prepareStatement(sql)) {
            for (int i=0; i<values.length; i++) query.setString(i+1, values[i]);
            try (var rows = query.executeQuery()) {
                while (rows.next()) {
                    String id = rows.getString("batch");
                    var batch = results.get(id);
                    if (batch == null) {
                        var request = JSON.readValue(rows.getString("payload"), Request.class);
                        batch = new Batch(rows.getLong("seq"), id, rows.getString("app"), rows.getString("request_key"),
                                request, new ArrayList<>());
                        results.put(id, batch);
                    }
                    Step step = JSON.readValue(rows.getString("step"), Step.class);
                    step.id = rows.getString("id");
                    step.attemptId = rows.getString("attempt");
                    step.createdAt = time(rows, "created");
                    step.startedAt = time(rows, "started");
                    step.finishedAt = time(rows, "finished");
                    step.stage = rows.getString("stage");
                    String status = rows.getString("status"), result = rows.getString("result");
                    if (result != null) {
                        step.result = JSON.readValue(result, Result.class);
                        if (status.equals("succeeded")) step.version = rows.getInt("revision");
                    } else switch (status) {
                        case "cancelling" -> step.cancelling = true;
                        case "cancelled" -> step.result = Result.from(Execution.Outcome.cancelled());
                        case "cleanup_pending" -> step.result = Result.from(Execution.Outcome.pending());
                        case "interrupted" -> step.result = Result.from(Execution.Outcome.recovered("running", step.location));
                        case "running", "queued" -> {}
                        default -> throw new IOException("Unrecognized task state");
                    }
                    batch.steps().add(step);
                }
            }
        }
        return List.copyOf(results.values());
    }

    private List<Batch> find(boolean content, String where, String... keys) throws IOException {
        try (var db = connections.open()) { return select(db, content, where, keys); }
        catch (SQLException error) { throw new IOException("Cannot read tasks"); }
    }

    private static Batch one(List<Batch> batches) { return batches.isEmpty() ? null : batches.getFirst(); }

    private static String replay(Batch old, App app, Request request) {
        if (old == null) return null;
        if (!RunBook.allowed(app, old)) throw new Denied(403, "任务授权已变更");
        if (!old.request().equals(request)) throw new Denied(409, "请求标识已用于其他内容");
        return old.id();
    }

    private static final String KEY = "b.app=? AND b.project=? AND b.request_key=?";
    private static final String SUBJECT = "b.app=? AND b.project=? AND JSON_UNQUOTE(JSON_EXTRACT(b.payload,'$.requirementId'))=?";
    private static List<String> revisions(List<Batch> batches) {
        return batches.stream().flatMap(b -> b.steps().stream()).map(s -> s.id + "/" + s.state()).toList();
    }

    @Override public String submit(App app, String key, Request request, Directory source) throws IOException {
        if (!app.enabled() || !source.applications().contains(app)) throw new Denied(403, "应用已停用或变更");
        String[] identity = {app.id(), request.projectId(), key};
        String[] subject = {app.id(), request.projectId(), request.requirementId()};
        String old = replay(one(find(true, KEY, identity)), app, request);
        if (old != null) return old;
        var targets = source.resolve(app, request);
        catalog.refresh();
        if (!source.applications().contains(app)) throw new Denied(409, "系统配置已更新");
        var published = catalog.version();
        var history = find(true, SUBJECT, subject);
        String replayed = replay(one(find(true, KEY, identity)), app, request);
        if (replayed != null) return replayed;
        var prepared = RunBook.prepare(app, request, source, directory, targets, history);
        var tasks = new ArrayList<NewTask>();
        for (int i = 0; i < prepared.steps().size(); i++) {
            var step = prepared.steps().get(i);
            var work = prepared.work().get(i);
            int prior = history.stream().flatMap(b -> b.steps().stream()).filter(s -> s.session.equals(step.session))
                    .mapToInt(s -> s.version).max().orElse(0);
            var ticket = new Ticket(step, step.pin.skillText(), work.instruction(), work.history(),
                    request.intent().equals("ask") ? 0 : prior + 1);
            tasks.add(new NewTask(step.pin.environmentId(), JSON.writeValueAsString(ticket)));
        }
        var next = new NewBatch(app.id(), request.projectId(), key, JSON.writeValueAsString(request), tasks);
        try {
            return state.transaction(tx -> {
                catalog.ensureCurrent(tx, published);
                var saved = replay(one(select(tx.db(), true, KEY, identity)), app, request);
                if (saved != null) return saved;
                if (!revisions(history).equals(revisions(select(tx.db(), false, SUBJECT, subject))))
                    throw new Denied(409, "该业务的执行记录已变化，请重新提交");
                return MysqlQueue.submit(tx.db(), next);
            });
        } catch (Registry.Conflict conflict) { throw new Denied(409, conflict.getMessage()); }
    }

    @Override public List<RunBook.View> read(App app, String id) throws IOException {
        return RunBook.project(app, one(find(true, "b.id=? AND b.app=?", id, app.id())));
    }

    @Override public List<Map<String,Object>> summaries() throws IOException {
        return find(false, "1=1").stream().flatMap(b -> b.steps().stream()
                .map(s -> BusinessRun.project(b,s,false))).toList();
    }

    @Override public Map<String,Object> detail(String batch, String id) throws IOException {
        var entry = one(find(true, "t.batch=? AND t.id=?", batch, id));
        return entry == null ? null : BusinessRun.project(entry, entry.steps().getFirst(), true);
    }

    @Override public Map<String,Object> cancel(String batch, String id) throws IOException {
        if (find(false, "t.batch=? AND t.id=?", batch, id).isEmpty()) return null;
        try {
            if (!queue.cancel(id)) throw new Denied(409, "任务状态已变化，请刷新后重试");
            var step = find(false, "t.batch=? AND t.id=?", batch, id).getFirst().steps().getFirst();
            return Map.of("caseId", batch, "id", id, "status", step.state());
        } catch (SQLException failed) { throw new IOException("Cannot cancel task"); }
    }

    @Override public void revoke(Directory source) throws IOException {
        try {
            for (var batch : find(true, "t.status IN ('running','queued')"))
                for (var step : batch.steps()) if (RunBook.grant(source, batch, step) == null) queue.cancel(step.id);
            try (var db = connections.open(); var query = db.prepareStatement("""
                    SELECT t.id, t.snapshot FROM kq_task t JOIN kq_batch b ON t.batch=b.id
                    WHERE t.status IN ('running','queued') AND JSON_EXTRACT(b.payload,'$.embedded')=true
                    """); var rows = query.executeQuery()) {
                while (rows.next()) {
                    var input = JSON.readValue(rows.getString(2), Embedded.class);
                    if (!input.allowed(source)) queue.cancel(rows.getString(1));
                }
            }
        } catch (SQLException unavailable) { throw new IOException("Cannot revoke task"); }
    }

    private void consume() {
        while (!closing) {
            try {
                Claim expired = queue.reclaim(owner, TTL);
                Claim claim = expired != null ? expired : queue.claim(owner, TTL);
                if (claim == null) { Thread.sleep(300); continue; }
                var worker = Thread.ofVirtual().unstarted(() -> run(claim, expired != null));
                workers.add(worker);
                worker.start();
            } catch (InterruptedException stopped) { break; }
            catch (SQLException | RuntimeException unavailable) {
                try { Thread.sleep(1000); } catch (InterruptedException stopped) { break; }
            }
        }
    }

    private void run(Claim claim, boolean recover) {
        var lease = claim.lease();
        var worker = Thread.currentThread();
        var ended = new CountDownLatch(1);
        try {
            catalog.refresh();
            var node = JSON.readTree(claim.snapshot());
            var embedded = node.has("input") ? JSON.treeToValue(node, Embedded.class) : null;
            var ticket = embedded == null ? JSON.treeToValue(node, Ticket.class) : null;
            var work = ticket == null ? null : ticket.work(lease);
            String location = embedded == null ? ticket.step.location : embedded.target.location();
            // Interrupting a heartbeat inside JDBC can cause a late connection error which
            // interrupts the owner in the middle of its terminal commit. Signal a normal exit.
            Thread.startVirtualThread(() -> {
                try {
                    while (!closing && !worker.isInterrupted() && !ended.await(900, TimeUnit.MILLISECONDS)) {
                        if (!recover) catalog.refresh();
                        if (!queue.renew(lease, TTL)) {
                            interruptRunning(ended, worker);
                            return;
                        }
                    }
                } catch (InterruptedException | IOException | SQLException | RuntimeException unavailable) {
                    interruptRunning(ended, worker);
                }
            });
            if (recover) {
                // An expired lease authorizes cleanup only. A PID on a different host proves nothing.
                if (!"kubernetes".equals(location)) return;
                if (embedded == null) directory.recover(work.pin(), work.runId(), work.attemptId());
                else directory.recover(embedded);
                stopHeartbeat(ended);
                queue.confirmCleanup(lease);
                return;
            }
            if (embedded != null && !embedded.allowed(directory)) {
                stopHeartbeat(ended);
                queue.cancel(lease.taskId());
                queue.confirmCleanup(lease);
                return;
            }
            if (embedded == null) {
                var batch = one(find(true, "t.id=?", work.runId()));
                if (closing || batch == null || RunBook.grant(directory, batch, ticket.step) == null) {
                    stopHeartbeat(ended);
                    queue.cancel(work.runId());
                    queue.confirmCleanup(lease);
                    return;
                }
            }
            var progress = new Progress() {
                public boolean admitted() {
                    try { return !closing && queue.renew(lease, TTL); }
                    catch (SQLException unavailable) { return false; }
                }
                public void pid(long pid) {}
                public void stage(String value) {
                    try { if (!queue.progress(lease, value)) interruptRunning(ended, worker); }
                    catch (SQLException unavailable) { interruptRunning(ended, worker); }
                }
            };
            var result = embedded == null ? directory.run(work, progress) : directory.run(embedded, progress);
            stopHeartbeat(ended);
            publish(lease, location, result);
        } catch (IOException | SQLException | RuntimeException failure) {
            // Never release on an ambiguous failure. A new owner must reconcile the original target.
            var location = Arrays.stream(failure.getStackTrace()).filter(f -> f.getClassName().startsWith("kumo."))
                    .findFirst().map(f -> f.getFileName() + " line " + f.getLineNumber()).orElse("driver");
            System.err.printf("Task awaiting lease reconciliation (%s, %s, SQL %s)%n", location,
                    failure.getClass().getSimpleName(), failure instanceof SQLException sql ? sql.getSQLState() : "-");
        } finally {
            synchronized (ended) { ended.countDown(); }
            workers.remove(worker);
        }
    }

    static void stopHeartbeat(CountDownLatch ended) {
        synchronized (ended) { ended.countDown(); }
        Thread.interrupted();
    }

    static void interruptRunning(CountDownLatch ended, Thread worker) {
        synchronized (ended) {
            if (ended.getCount() != 0) worker.interrupt();
        }
    }

    // Retry only the fenced terminal update. A lost acknowledgement must never replay the Worker.
    private void publish(Lease lease, String location, Result result) throws IOException, SQLException {
        String json = JSON.writeValueAsString(result);
        for (int attempt = 0; ; attempt++) {
            try {
                if ("cleanup_pending".equals(result.status())) queue.cleanupPending(lease);
                else if ("cancelled".equals(result.status())) {
                    if (!queue.confirmCleanup(lease))
                        queue.finish(lease, "failed", JSON.writeValueAsString(Result.from(
                                Execution.Outcome.recovered("running", location))));
                } else if (!queue.finish(lease, result.status(), json)) queue.confirmCleanup(lease);
                return;
            } catch (SQLException unavailable) {
                if (attempt >= 2 || unavailable.getSQLState() == null ||
                        !(unavailable.getSQLState().startsWith("08") || unavailable.getSQLState().equals("40001")))
                    throw unavailable;
                Thread.interrupted();
                try { Thread.sleep(100L << attempt); }
                catch (InterruptedException shutdown) { Thread.interrupted(); }
            }
        }
    }

    @Override public void shutdown() {
        closing = true;
        if (dispatcher != null) dispatcher.interrupt();
        workers.forEach(Thread::interrupt);
        long deadline = System.nanoTime() + Duration.ofSeconds(6).toNanos();
        for (var worker : workers) {
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) break;
            try { worker.join(Duration.ofNanos(remaining)); }
            catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); break; }
        }
    }
}
