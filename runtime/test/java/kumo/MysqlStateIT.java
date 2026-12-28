package kumo;

import java.io.IOException;
import java.sql.*;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class MysqlStateIT {
    static Connection connect() throws SQLException {
        String url = System.getenv("KUMO_TEST_JDBC_URL");
        String password = System.getenv("KUMO_TEST_JDBC_PASSWORD");
        if (url == null || !url.matches("jdbc:mysql://127\\.0\\.0\\.1:[0-9]+/kumo_test_[0-9a-f]{16}\\?.+")
                || password == null) throw new IllegalStateException("Use a disposable loopback MySQL test database");
        return DriverManager.getConnection(url, "kumo_test", password);
    }

    static MysqlState replica(String id) throws IOException {
        var db = new MysqlState(MysqlStateIT::connect, id);
        db.initialize();
        return db;
    }

    @Test void isolatedBinarySnapshotsAndOptimisticWrites() throws Exception {
        var a = replica("config");
        var b = replica("config");
        var other = replica("Config");
        assertEquals(0, a.read("config.json").version());
        byte[] bytes = { 0, 1, -1, 42 };
        var saved = a.write("config.json", 0, bytes);
        bytes[0] = 7;
        assertEquals(0, saved.bytes()[0]);
        saved.bytes()[1] = 99;
        var snapshot = b.snapshot(List.of("config.json", "Config.json"));
        assertArrayEquals(new byte[]{0, 1, -1, 42}, snapshot.get("config.json").bytes());
        assertNull(snapshot.get("Config.json").bytes());
        assertNull(other.read("config.json").bytes());
        assertThrows(Registry.Conflict.class, () -> b.write("config.json", 0, bytes));
        assertEquals(2, a.write("config.json", 1, new byte[0]).version());
        assertThrows(Registry.Conflict.class, () -> b.write("config.json", 1, bytes));
        assertEquals(0, b.read("config.json").bytes().length);
    }

    @Test void conflictingOrFailedTransactionsRollBackEveryKey() throws Exception {
        var a = replica("rollback");
        var b = replica("rollback");
        a.write("a", 0, new byte[]{1});
        assertThrows(Registry.Conflict.class, () -> b.transaction(tx -> {
            tx.write("b", 0, new byte[]{2});
            return tx.write("a", 0, new byte[]{2});
        }));
        assertNull(a.read("b").bytes());
        assertThrows(IOException.class, () -> a.transaction(tx -> {
            tx.write("a", tx.read("a").version(), new byte[]{3});
            throw new IOException("Cancelled");
        }));
        assertArrayEquals(new byte[]{1}, b.read("a").bytes());
        var failed = new MysqlState(() -> { throw new SQLException("sensitive-config"); }, "other");
        var error = assertThrows(IOException.class, () -> failed.read("a"));
        assertFalse(error.toString().contains("sensitive-config"));
        assertNull(error.getCause());
    }

    @Test void concurrentWritersCannotBothCreateAndSnapshotsNeverTear() throws Exception {
        var first = replica("atomic");
        var second = replica("atomic");
        var barrier = new CyclicBarrier(2);
        try (var pool = Executors.newFixedThreadPool(2)) {
            List<Future<Boolean>> attempts = new ArrayList<>();
            for (var db : List.of(first, second)) {
                attempts.add(pool.submit(() -> {
                    barrier.await(5, TimeUnit.SECONDS);
                    try {
                        db.write("once", 0, new byte[]{1});
                        return true;
                    } catch (Registry.Conflict conflict) { return false; }
                }));
            }
            assertNotEquals(attempts.getFirst().get(10, TimeUnit.SECONDS), attempts.getLast().get(10, TimeUnit.SECONDS));
            var writer = pool.submit(() -> {
                for (byte i = 1; i <= 15; i++) {
                    byte[] payload = { i };
                    first.transaction(tx -> {
                        tx.write("left", tx.read("left").version(), payload);
                        return tx.write("right", tx.read("right").version(), payload);
                    });
                }
                return true;
            });
            do {
                var view = second.snapshot(List.of("left", "right"));
                assertArrayEquals(view.get("left").bytes(), view.get("right").bytes());
            } while (!writer.isDone());
            assertTrue(writer.get(20, TimeUnit.SECONDS));
            assertEquals(15, second.read("right").version());
        }
    }
}
