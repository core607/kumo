package kumo;

import java.io.IOException;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.*;

import static kumo.Access.JSON;

/** The sample caller owns its decisions. Queue admission and the caller's update commit together. */
final class MysqlDemo {
    record Entry(Demo.Snapshot snapshot, String batch) {}
    private final MysqlRuntime db;
    private final String key;
    private final String source;
    private long version;
    private String batch, task;

    MysqlDemo(MysqlRuntime db, String source) {
        this.db = db;
        this.source = source;
        key = "sample." + source;
    }

    void initialize(Demo.Snapshot initial) throws IOException {
        if (version != 0) return;
        db.state().transaction(tx -> {
            if (tx.read(key).version() == 0)
                tx.write(key, 0, JSON.writeValueAsBytes(new Entry(initial, null)));
            return null;
        });
    }

    long configuration() { return db.catalog().version(); }

    void save(Demo.Snapshot next, Attempt attempt, long configuration, boolean cancel) throws IOException {
        var value = db.state().transaction(tx -> {
            if (tx.read(key).version() != version) throw new Registry.Conflict("需求已更新，请刷新");
            String pending = null;
            if (attempt != null) {
                db.catalog().ensureCurrent(tx, configuration);
                var pin = next.runs().getLast().pin();
                String project = "shopdemo";
                String node = attempt.action().equals("design") ? "design" : "analysis";
                var body = new MysqlRuns.Embedded(attempt, pin.target(), pin.timeoutSeconds(), false,
                        project, node);
                var task = new MysqlQueue.NewTask(pin.environmentId(), JSON.writeValueAsString(body));
                pending = MysqlQueue.submit(tx.db(), new MysqlQueue.NewBatch(pin.target().application(), project,
                        attempt.attemptId(), "{\"embedded\":true}", List.of(task)));
            } else if (cancel) {
                if (task == null || !MysqlQueue.cancel(tx.db(), task))
                    throw new Registry.Conflict("任务状态已变化，请刷新");
                pending = batch;
            }
            var entry = new Entry(next, pending);
            tx.write(key, version, JSON.writeValueAsBytes(entry));
            return entry;
        });
        version++;
        batch = value.batch;
    }

    Demo.Snapshot load() throws IOException {
        var value = db.state().read(key);
        version = value.version();
        if (version == 0) return new Demo.Snapshot(UUID.randomUUID().toString(),0,"",0,List.of(),List.of());
        var entry = JSON.readValue(value.bytes(), Entry.class);
        batch = entry.batch;
        var current = entry.snapshot;
        if (batch == null) return current;
        var run = current.runs().getLast();
        try (var connection = db.connections().open(); var query = connection.prepareStatement("""
                SELECT id,status,result,finished,
                    (SELECT kind FROM kq_event WHERE task=t.id AND kind IN ('started','working')
                     ORDER BY seq DESC LIMIT 1) AS stage FROM kq_task t WHERE batch=?
                """)) {
            query.setString(1, batch);
            try (var row = query.executeQuery()) {
                if (!row.next()) throw new IOException("Missing submitted task");
                task = row.getString("id");
                String status = row.getString("status"), stage = row.getString("stage");
                var done = row.getObject("finished", LocalDateTime.class);
                if (status.equals("queued")) return current;
                if (status.equals("running") || status.equals("cancelling"))
                    return current.complete(run.progress(status, stage == null ? "" : stage, 0));
                Execution.Outcome result = switch (status) {
                    case "cleanup_pending" -> Execution.Outcome.pending();
                    case "cancelled" -> Execution.Outcome.cancelled();
                    case "interrupted" -> Execution.Outcome.recovered("running", run.location());
                    default -> JSON.readValue(row.getString("result"), Execution.Outcome.class);
                };
                return current.complete(run.progress(run.status(), stage, 0).finish(result,
                        done == null ? "" : done.toInstant(ZoneOffset.UTC).toString()));
            }
        } catch (SQLException error) { throw new IOException("Cannot read queued work"); }
    }
}
