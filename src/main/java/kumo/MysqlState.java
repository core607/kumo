package kumo;

import java.io.IOException;
import java.sql.*;
import java.util.*;

/** An installation is the unit of configuration publication, including first writes of absent keys. */
final class MysqlState {
    record Value(long version, byte[] bytes) {
        Value { if (bytes != null) bytes = bytes.clone(); }
        @Override public byte[] bytes() { return bytes == null ? null : bytes.clone(); }
        @Override public String toString() { return "Value[version=" + version + "]"; }
    }

    @FunctionalInterface
    interface Work<T> { T run(Tx tx) throws IOException, SQLException; }

    private static final Value ABSENT = new Value(0, null);
    private final MysqlQueue.Connections connections;
    private final String installation;

    MysqlState(MysqlQueue.Connections connections, String installationId) {
        if (installationId == null || !installationId.matches("[A-Za-z0-9][A-Za-z0-9_.:-]{0,119}"))
            throw new IllegalArgumentException("Invalid installation identifier");
        this.connections = Objects.requireNonNull(connections);
        installation = installationId;
    }

    void initialize() throws IOException {
        try (var db = connections.open(); var seed = db.prepareStatement("""
                INSERT INTO ks_installation VALUES (?) ON DUPLICATE KEY UPDATE installation=installation
                """)) {
            seed.setString(1, installation);
            seed.executeUpdate();
        } catch (SQLException error) {
            throw unavailable();
        }
    }

    private static IOException unavailable() {
        // Driver messages may contain credentials, SQL values or private deployment details.
        return new IOException("Configuration store unavailable");
    }

    private static void check(String key) {
        if (key == null || !key.matches("[A-Za-z0-9][A-Za-z0-9_.:/-]{0,189}"))
            throw new IllegalArgumentException("Invalid state key");
    }

    Value read(String key) throws IOException { return snapshot(List.of(key)).get(key); }

    /** One consistent, non-locking InnoDB read across the requested keys. */
    Map<String, Value> snapshot(Collection<String> keys) throws IOException {
        var values = new LinkedHashMap<String, Value>();
        for (var key : keys) {
            check(key);
            values.put(key, ABSENT);
        }
        if (values.isEmpty()) return Map.of();
        String slots = String.join(",", Collections.nCopies(values.size(), "?"));
        try (var db = connections.open(); var select = db.prepareStatement(
                "SELECT state_key,revision,payload FROM ks_state WHERE installation=? AND state_key IN (" + slots + ")")) {
            db.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
            select.setString(1, installation);
            int i = 2;
            for (var key : values.keySet()) select.setString(i++, key);
            try (var rows = select.executeQuery()) {
                while (rows.next()) values.put(rows.getString(1), new Value(rows.getLong(2), rows.getBytes(3)));
            }
            return Map.copyOf(values);
        } catch (SQLException error) {
            throw unavailable();
        }
    }

    Value write(String key, long expected, byte[] bytes) throws IOException {
        return transaction(tx -> tx.write(key, expected, bytes));
    }

    <T> T transaction(Work<T> work) throws IOException {
        try (var db = connections.open()) {
            db.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
            db.setAutoCommit(false);
            try {
                try (var lock = db.prepareStatement("SELECT 1 FROM ks_installation WHERE installation=? FOR UPDATE")) {
                    lock.setString(1, installation);
                    try (var row = lock.executeQuery()) {
                        if (!row.next()) throw unavailable();
                    }
                }
                var result = work.run(new Tx(db));
                db.commit();
                return result;
            } catch (Exception | Error failed) {
                try { db.rollback(); } catch (SQLException ignored) { /* Close the connection below. */ }
                throw failed;
            }
        } catch (SQLException error) {
            throw unavailable();
        }
    }

    final class Tx {
        private final Connection db;
        private Tx(Connection db) { this.db = db; }
        Connection db() { return db; }
        String installation() { return installation; }

        Value read(String key) throws SQLException {
            check(key);
            try (var stmt = db.prepareStatement("""
                    SELECT revision,payload FROM ks_state WHERE installation=? AND state_key=? FOR UPDATE
                    """)) {
                stmt.setString(1, installation);
                stmt.setString(2, key);
                try (var row = stmt.executeQuery()) {
                    return row.next() ? new Value(row.getLong(1), row.getBytes(2)) : ABSENT;
                }
            }
        }

        Value write(String key, long expected, byte[] bytes) throws SQLException {
            check(key);
            if (expected < 0 || expected == Long.MAX_VALUE || bytes == null || bytes.length > 0xFFFFFF)
                throw new IllegalArgumentException("Invalid state revision or size");
            var next = new Value(expected + 1, bytes);
            String sql = expected == 0
                    ? "INSERT INTO ks_state(payload,installation,state_key,revision) VALUES (?,?,?,1)"
                    : "UPDATE ks_state SET payload=?,revision=revision+1 WHERE installation=? AND state_key=? AND revision=?";
            try (var stmt = db.prepareStatement(sql)) {
                stmt.setBytes(1, next.bytes);
                stmt.setString(2, installation);
                stmt.setString(3, key);
                if (expected != 0) stmt.setLong(4, expected);
                if (stmt.executeUpdate() == 1) return next;
            } catch (SQLException error) {
                if (error.getErrorCode() != 1062) throw error;
            }
            throw new Registry.Conflict("配置已更新，请刷新后重试");
        }
    }
}
