package kumo;

import java.io.IOException;
import java.nio.file.*;
import java.sql.SQLException;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

import static java.nio.charset.StandardCharsets.UTF_8;

/** One publication revision covers the configuration dependencies of a run, across all catalogs. */
final class MysqlCatalog implements AutoCloseable {
    private static final String REVISION = "catalog.revision";
    private static final Set<String> KEYS = Set.of(REVISION, "registry.json", "engines.json", "policy.json",
            "applications.json", "systems.json", "clusters.json", "execution-environments.json",
            "models.json", "skills.json", "mcp.json");
    private static final Map<Path,MysqlCatalog> ROOTS = new ConcurrentHashMap<>();

    @FunctionalInterface interface Reload { void load() throws IOException; }
    @FunctionalInterface interface Related { void update(MysqlState.Tx tx) throws SQLException; }

    private final MysqlState database;
    private final Path root;
    private final CredentialStore credentials;
    private final List<Reload> listeners = new ArrayList<>();
    private final Object refreshLock = new Object();
    private volatile Map<String,MysqlState.Value> snapshot;
    private volatile boolean reloading;

    MysqlCatalog(Path data, MysqlState state, Map<String,String> env) throws IOException {
        database = state;
        root = data.toAbsolutePath().normalize();
        credentials = new CredentialStore(env.get("KUMO_CREDENTIAL_KEY"));
        database.transaction(tx -> {
            var marker = tx.read("catalog.credentials");
            if (marker.bytes() == null)
                tx.write("catalog.credentials", 0, credentials.seal("kumo:store", "external").getBytes(UTF_8));
            else if (!"external".equals(credentials.open("kumo:store", new String(marker.bytes(), UTF_8))))
                throw new IOException("Credential key mismatch");
            return null;
        });
        snapshot = database.snapshot(KEYS);
        if (ROOTS.putIfAbsent(root, this) != null) throw new IOException("Configuration path is already in use");
    }

    @Override public void close() { ROOTS.remove(root, this); }

    private static MysqlCatalog catalog(Path data) { return ROOTS.get(data.toAbsolutePath().normalize()); }
    private static MysqlCatalog owner(Path file) {
        return KEYS.contains(file.getFileName().toString()) ? catalog(file.toAbsolutePath().getParent()) : null;
    }

    static CredentialStore credentials(Path data) {
        var catalog = catalog(data);
        return catalog == null ? null : catalog.credentials;
    }

    static boolean exists(Path file) {
        var catalog = owner(file);
        return catalog == null ? Files.exists(file) : catalog.snapshot.get(file.getFileName().toString()).version() > 0;
    }

    static <T> T read(Path file, Class<T> type) throws IOException {
        var catalog = owner(file);
        if (catalog == null) return Access.JSON.readValue(file.toFile(), type);
        try {
            return Objects.requireNonNull(Access.JSON.readValue(
                    catalog.snapshot.get(file.getFileName().toString()).bytes(), type));
        } catch (IOException | RuntimeException invalid) {
            throw new IOException("Invalid shared configuration");
        }
    }

    // Only called by constructors. A competing replica may have installed a different default.
    static void seed(Path file, Object initial, Related related) throws IOException {
        var catalog = owner(file);
        if (catalog == null) {
            Registry.save(file, initial);
            return;
        }
        String key = file.getFileName().toString();
        byte[] bytes = Access.JSON.writeValueAsBytes(initial);
        catalog.database.transaction(tx -> {
            if (tx.read(key).version() == 0) {
                tx.write(key, 0, bytes);
                related.update(tx);
                tx.write(REVISION, tx.read(REVISION).version(), new byte[0]);
            }
            return null;
        });
        catalog.refresh();
    }

    static boolean persist(Path file, byte[] bytes, Related related) throws IOException {
        var catalog = owner(file);
        if (catalog == null) return false;
        catalog.publish(file.getFileName().toString(), bytes, related);
        return true;
    }

    private synchronized void publish(String key, byte[] bytes, Related related) throws IOException {
        long expected = version();
        var next = new HashMap<>(snapshot);
        database.transaction(tx -> {
            ensureCurrent(tx, expected);
            next.put(key, tx.write(key, next.get(key).version(), bytes));
            related.update(tx);
            next.put(REVISION, tx.write(REVISION, expected, new byte[0]));
            return null;
        });
        snapshot = Map.copyOf(next);
    }

    long version() {
        long current = snapshot.get(REVISION).version();
        return reloading ? -1 : current;
    }

    void ensureCurrent(MysqlState.Tx tx) throws IOException, SQLException { ensureCurrent(tx, version()); }

    // No catalog or owner monitor may be acquired while holding the installation row lock.
    void ensureCurrent(MysqlState.Tx tx, long expected) throws IOException, SQLException {
        if (reloading || expected != version() || tx.read(REVISION).version() != expected)
            throw new Registry.Conflict("配置已更新，请刷新后重试");
    }

    static void onRefresh(Path data, Reload action) {
        var catalog = catalog(data);
        if (catalog != null) catalog.listeners.add(action);
    }

    void refresh() throws IOException {
        synchronized (refreshLock) {
            synchronized (this) {
                if (!reloading && database.read(REVISION).version() == version()) return;
                var next = database.snapshot(KEYS);
                reloading = true;
                snapshot = next;
            }
            // Never take the publish monitor while waiting on a catalog owner. On failure,
            // reject all writes and retry the entire snapshot on the next request.
            for (var listener : listeners) listener.load();
            reloading = false;
        }
    }
}
