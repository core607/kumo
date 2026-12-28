package kumo;

import java.sql.*;
import java.time.Duration;
import java.util.*;

/** Each call uses its own connection. Execution and cleanup happen outside transactions. */
final class MysqlQueue {
    interface Connections { Connection open() throws SQLException; }
    private interface Transaction<T> { T run(Connection db) throws SQLException; }
    private interface Row<T> { T read(ResultSet rs) throws SQLException; }

    record Allocation(int limit, int used) {}
    record Capacity(int version, int total, Map<String, Allocation> applications) {}
    record NewTask(String environment, String snapshot) {}
    record NewBatch(String app, String project, String key, String request, List<NewTask> tasks) {}
    record Lease(String taskId, String attemptId, String owner, long epoch) {
        Lease { identifier(taskId); identifier(attemptId); identifier(owner); }
    }
    record Claim(Lease lease, String batchId, String environment, String app, String snapshot) {}
    record Task(String id, String attemptId, String environment, String status, String result) {}
    record Event(long sequence, long epoch, String kind, String utc) {}

    private final Connections connections;
    MysqlQueue(Connections connections) { this.connections = connections; }

    private <T> T transaction(Transaction<T> action) throws SQLException {
        try (var db = connections.open()) {
            db.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
            db.setAutoCommit(false);
            try {
                T result = action.run(db);
                db.commit();
                return result;
            } catch (SQLException | RuntimeException error) {
                try { db.rollback(); } catch (SQLException rollback) { error.addSuppressed(rollback); }
                throw error;
            }
        }
    }

    private static int update(Connection db, String sql, Object... args) throws SQLException {
        try (var stmt = db.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) stmt.setObject(i + 1, args[i]);
            return stmt.executeUpdate();
        }
    }

    private static <T> List<T> query(Connection db, String sql, Row<T> row, Object... args) throws SQLException {
        try (var stmt = db.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) stmt.setObject(i + 1, args[i]);
            try (var rs = stmt.executeQuery()) {
                var results = new ArrayList<T>();
                while (rs.next()) results.add(row.read(rs));
                return List.copyOf(results);
            }
        }
    }

    private static void event(Connection db, String task, String kind) throws SQLException {
        update(db, "INSERT INTO kq_event(task,epoch,kind,happened) SELECT id,epoch,?,UTC_TIMESTAMP(6) FROM kq_task WHERE id=?",
                kind, task);
    }

    private static void identifier(String id) {
        if (id == null || !id.matches("[A-Za-z0-9][A-Za-z0-9_.:-]{0,119}")) throw new IllegalArgumentException();
    }

    private static long micros(Duration ttl) {
        if (ttl.toMillis() < 1 || ttl.compareTo(Duration.ofDays(1)) > 0) throw new IllegalArgumentException();
        return ttl.toNanos() / 1000;
    }

    private static Capacity capacity(Connection db, String env, String lock) throws SQLException {
        var current = query(db, "SELECT version,capacity FROM kq_environment WHERE env=?" + lock,
                r -> new int[]{r.getInt(1), r.getInt(2)}, env);
        if (current.isEmpty()) return new Capacity(0, 0, Map.of());
        var apps = new TreeMap<String, Allocation>();
        for (var row : query(db, "SELECT app,slots,used FROM kq_quota WHERE env=? ORDER BY app" + lock,
                r -> Map.entry(r.getString(1), new Allocation(r.getInt(2), r.getInt(3))), env))
            apps.put(row.getKey(), row.getValue());
        return new Capacity(current.getFirst()[0], current.getFirst()[1], Map.copyOf(apps));
    }

    Capacity capacity(String env) throws SQLException {
        identifier(env);
        return transaction(db -> capacity(db, env, " FOR SHARE"));
    }

    /** Omitting a previous application reduces its allocation to zero. */
    Capacity configure(String env, int version, int total, Map<String, Integer> grants) throws SQLException {
        return transaction(db -> configure(db, env, version, total, grants));
    }

    static Capacity configure(Connection db, String env, int version, int total, Map<String, Integer> grants) throws SQLException {
        identifier(env);
        var limits = new TreeMap<>(grants);
        limits.keySet().forEach(MysqlQueue::identifier);
        if (total < 0 || limits.values().stream().anyMatch(n -> n < 0) ||
                limits.values().stream().mapToLong(Integer::longValue).sum() > total)
            throw new IllegalArgumentException("分配额度超过环境容量或小于零");
        update(db, "INSERT INTO kq_environment VALUES (?,0,0) ON DUPLICATE KEY UPDATE env=env", env);
        var current = capacity(db, env, " FOR UPDATE");
        if (current.version != version) throw new Registry.Conflict("环境额度已更新");
        current.applications.forEach((app, allocation) -> {
            limits.putIfAbsent(app, 0);
            if (limits.get(app) < allocation.used) throw new Registry.Conflict("额度不能低于当前使用量");
        });
        for (var entry : limits.entrySet()) {
            if (entry.getValue() == 0 && !query(db,
                    "SELECT 1 FROM kq_task WHERE env=? AND app=? AND status='queued' LIMIT 1",
                    r -> true, env, entry.getKey()).isEmpty())
                throw new Registry.Conflict("仍有排队任务，请等待完成或先取消");
            update(db, "INSERT INTO kq_quota(env,app,slots) VALUES (?,?,?) ON DUPLICATE KEY UPDATE slots=?",
                    env, entry.getKey(), entry.getValue(), entry.getValue());
        }
        update(db, "UPDATE kq_environment SET capacity=?,version=version+1 WHERE env=?", total, env);
        return capacity(db, env, "");
    }

    /** Compare the caller request only. Configuration may have changed since the first acceptance. */
    String submit(NewBatch batch) throws SQLException {
        return transaction(db -> submit(db, batch));
    }

    static String submit(Connection db, NewBatch batch) throws SQLException {
        identifier(batch.app);
        identifier(batch.project);
        identifier(batch.key);
        var tasks = List.copyOf(batch.tasks);
        if (batch.request == null || tasks.isEmpty() || tasks.size() > 16) throw new IllegalArgumentException();
        String id = UUID.randomUUID().toString();
        update(db, "INSERT INTO kq_batch VALUES (?,?,?,?,?) ON DUPLICATE KEY UPDATE id=id",
                id, batch.app, batch.project, batch.key, batch.request);
        var saved = query(db, "SELECT id,payload FROM kq_batch WHERE app=? AND project=? AND request_key=?",
                r -> Map.entry(r.getString(1), r.getString(2)), batch.app, batch.project, batch.key).getFirst();
        if (!batch.request.equals(saved.getValue())) throw new Registry.Conflict("请求标识已用于其他内容");
        if (!id.equals(saved.getKey())) return saved.getKey();
        for (var env : tasks.stream().map(NewTask::environment).distinct().sorted().toList()) {
            identifier(env);
            if (query(db, "SELECT slots FROM kq_quota WHERE env=? AND app=? AND slots>0 FOR SHARE",
                    r -> r.getInt(1), env, batch.app).isEmpty())
                throw new Registry.Conflict("接入系统在目标环境没有额度");
        }
        for (var task : tasks) {
            if (task.snapshot == null || task.snapshot.isBlank()) throw new IllegalArgumentException();
            String taskId = UUID.randomUUID().toString();
            update(db, """
                    INSERT INTO kq_task(id,attempt,batch,env,app,snapshot,status,created)
                    VALUES(?,?,?,?,?,?,'queued',UTC_TIMESTAMP(6))
                    """, taskId, UUID.randomUUID().toString(), id, task.environment, batch.app, task.snapshot);
            event(db, taskId, "queued");
        }
        return id;
    }

    List<Task> tasks(String batchId) throws SQLException {
        identifier(batchId);
        return transaction(db -> query(db, "SELECT id,attempt,env,status,result FROM kq_task WHERE batch=? ORDER BY seq",
                r -> new Task(r.getString(1), r.getString(2), r.getString(3), r.getString(4), r.getString(5)), batchId));
    }

    List<Event> events(String taskId) throws SQLException {
        identifier(taskId);
        return transaction(db -> query(db, "SELECT seq,epoch,kind,happened FROM kq_event WHERE task=? ORDER BY seq",
                r -> new Event(r.getLong(1), r.getLong(2), r.getString(3), r.getString(4)), taskId));
    }

    private static Claim assign(Connection db, String task, String owner, Duration ttl, boolean cleanup) throws SQLException {
        String status = cleanup ? "cleanup_pending" : "running";
        update(db, """
                UPDATE kq_task SET status=?,owner=?,epoch=epoch+1,started=COALESCE(started,UTC_TIMESTAMP(6)),
                expires=TIMESTAMPADD(MICROSECOND,?,UTC_TIMESTAMP(6)) WHERE id=?
                """, status, owner, micros(ttl), task);
        event(db, task, cleanup ? "reconciliation" : "claimed");
        return query(db, "SELECT attempt,epoch,batch,env,app,snapshot FROM kq_task WHERE id=?",
                r -> new Claim(new Lease(task, r.getString(1), owner, r.getLong(2)),
                        r.getString(3), r.getString(4), r.getString(5), r.getString(6)), task).getFirst();
    }

    Claim claim(String owner, Duration ttl) throws SQLException {
        identifier(owner);
        return transaction(db -> {
            var candidates = query(db, """
                    SELECT t.id,t.env,t.app FROM kq_task t JOIN kq_quota q USING(env,app)
                    WHERE t.status='queued' AND q.used < q.slots ORDER BY t.seq LIMIT 1 FOR UPDATE SKIP LOCKED
                    """, r -> new String[]{r.getString(1), r.getString(2), r.getString(3)});
            if (candidates.isEmpty()) return null;
            var next = candidates.getFirst();
            if (update(db, "UPDATE kq_quota SET used=used+1 WHERE env=? AND app=? AND used<slots", next[1], next[2]) != 1)
                throw new SQLException("Queue allocation changed under lock");
            return assign(db, next[0], owner, ttl, false);
        });
    }

    /** Recovery never grants permission to run the work again, or releases its slot. */
    Claim reclaim(String owner, Duration ttl) throws SQLException {
        identifier(owner);
        return transaction(db -> {
            var tasks = query(db, """
                    SELECT id FROM kq_task WHERE expires<=UTC_TIMESTAMP(6)
                    AND status IN ('running','cancelling','cleanup_pending')
                    ORDER BY expires,seq LIMIT 1 FOR UPDATE SKIP LOCKED
                    """, r -> r.getString(1));
            return tasks.isEmpty() ? null : assign(db, tasks.getFirst(), owner, ttl, true);
        });
    }

    private record Active(String status, String env, String app, boolean cancelled) {}

    private static Active lock(Connection db, String task) throws SQLException {
        var rows = query(db, "SELECT status,env,app,cancelled FROM kq_task WHERE id=? FOR UPDATE",
                r -> new Active(r.getString(1), r.getString(2), r.getString(3), r.getBoolean(4)), task);
        return rows.isEmpty() ? null : rows.getFirst();
    }

    // Check DB time in a new statement after acquiring the row lock, never before a lock wait.
    private static Active owned(Connection db, Lease lease) throws SQLException {
        var active = lock(db, lease.taskId);
        if (active == null || query(db, """
                SELECT 1 FROM kq_task WHERE id=? AND attempt=? AND owner=? AND epoch=? AND expires>UTC_TIMESTAMP(6)
                """, r -> true, lease.taskId, lease.attemptId, lease.owner, lease.epoch).isEmpty()) return null;
        return active;
    }

    boolean renew(Lease lease, Duration ttl) throws SQLException {
        return transaction(db -> {
            var active = owned(db, lease);
            if (active == null || active.status.equals("cancelling")) return false;
            update(db, "UPDATE kq_task SET expires=TIMESTAMPADD(MICROSECOND,?,UTC_TIMESTAMP(6)) WHERE id=?",
                    micros(ttl), lease.taskId);
            return true;
        });
    }

    boolean progress(Lease lease, String stage) throws SQLException {
        if (!Set.of("started", "working").contains(stage)) throw new IllegalArgumentException();
        return transaction(db -> {
            var active = owned(db, lease);
            if (active == null || !active.status.equals("running")) return false;
            event(db, lease.taskId, stage);
            return true;
        });
    }

    /** Transport could not confirm shutdown. Let a reconciler take over without returning capacity. */
    boolean cleanupPending(Lease lease) throws SQLException {
        return transaction(db -> {
            if (owned(db, lease) == null) return false;
            update(db, "UPDATE kq_task SET status='cleanup_pending',expires=UTC_TIMESTAMP(6) WHERE id=?", lease.taskId);
            event(db, lease.taskId, "cleanup_unconfirmed");
            return true;
        });
    }

    boolean cancel(String task) throws SQLException {
        return transaction(db -> cancel(db, task));
    }

    static boolean cancel(Connection db, String task) throws SQLException {
        identifier(task);
        var active = lock(db, task);
        if (active == null || active.cancelled) return false;
        switch (active.status) {
            case "queued" -> update(db, """
                    UPDATE kq_task SET cancelled=TRUE,status='cancelled',finished=UTC_TIMESTAMP(6) WHERE id=?
                    """, task);
            case "running" -> update(db, "UPDATE kq_task SET cancelled=TRUE,status='cancelling' WHERE id=?", task);
            case "cleanup_pending" -> update(db, "UPDATE kq_task SET cancelled=TRUE WHERE id=?", task);
            default -> { return false; }
        }
        event(db, task, active.status.equals("queued") ? "cancelled" : "cancel_requested");
        return true;
    }

    /** The caller has observed transport exit. A cancelled attempt can only acknowledge cleanup. */
    boolean finish(Lease lease, String status, String result) throws SQLException {
        if (!Set.of("succeeded", "failed", "timeout").contains(status) ||
                ("succeeded".equals(status) && result == null)) throw new IllegalArgumentException();
        return transaction(db -> {
            var active = owned(db, lease);
            return active != null && active.status.equals("running") && complete(db, lease, active, status, result);
        });
    }

    boolean confirmCleanup(Lease lease) throws SQLException {
        return transaction(db -> {
            var active = owned(db, lease);
            if (active == null || !Set.of("cancelling", "cleanup_pending").contains(active.status)) return false;
            return complete(db, lease, active, active.cancelled ? "cancelled" : "interrupted", null);
        });
    }

    private static boolean complete(Connection db, Lease lease, Active active, String status, String result) throws SQLException {
        update(db, """
                UPDATE kq_task SET status=?,result=?,owner=NULL,expires=NULL,finished=UTC_TIMESTAMP(6) WHERE id=?
                """, status, result, lease.taskId);
        if (update(db, "UPDATE kq_quota SET used=used-1 WHERE env=? AND app=? AND used>0", active.env, active.app) != 1)
            throw new SQLException("Missing queue reservation");
        event(db, lease.taskId, status);
        return true;
    }
}
