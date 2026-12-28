package kumo;

import java.io.IOException;
import java.nio.file.Path;
import java.nio.file.Files;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.Map;

/** One installation per MySQL database. All replicas share a credential key, never a data directory. */
record MysqlRuntime(MysqlQueue.Connections connections, MysqlState state, MysqlQueue queue,
                    MysqlCatalog catalog) implements AutoCloseable {
    static MysqlRuntime open(Path data, Map<String,String> env) throws IOException {
        // Reject malformed application configuration before the first schema or placement write.
        if (env.containsKey("KUMO_JDBC_URL")) new CredentialStore(env.get("KUMO_CREDENTIAL_KEY"));
        var connections = MysqlMigrations.prepare(env, false);
        if (connections == null) return null;
        var state = new MysqlState(connections, "default");
        state.initialize();
        checkPlacement(state, env, Path.of("/var/run/secrets/kubernetes.io/serviceaccount"));
        var queue = new MysqlQueue(connections);
        return new MysqlRuntime(connections, state, queue, new MysqlCatalog(data, state, env));
    }

    // A shared installation has one home cluster. Remote targets keep their own pinned credentials.
    static void checkPlacement(MysqlState state, Map<String,String> env, Path mount) throws IOException {
        byte[] identity;
        try {
            var hash = MessageDigest.getInstance("SHA-256");
            boolean inCluster = env.containsKey("KUBERNETES_SERVICE_HOST") && Files.isReadable(mount.resolve("token"));
            hash.update(env.getOrDefault("KUMO_EXECUTION","local").getBytes(StandardCharsets.UTF_8));
            if (inCluster) {
                for (String item : java.util.List.of(env.get("KUBERNETES_SERVICE_HOST"),
                        env.getOrDefault("KUBERNETES_SERVICE_PORT_HTTPS", env.getOrDefault("KUBERNETES_SERVICE_PORT", "443")),
                        Files.readString(mount.resolve("namespace")).strip())) {
                    hash.update((byte) 0);
                    hash.update(item.getBytes(StandardCharsets.UTF_8));
                }
                hash.update(Files.readAllBytes(mount.resolve("ca.crt")));
            } else if ("kubernetes".equals(env.get("KUMO_EXECUTION"))) {
                throw new IOException("Missing home cluster credentials");
            }
            identity = hash.digest();
        } catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
        state.transaction(tx -> {
            var stored = tx.read("runtime.placement");
            if (stored.version() == 0) tx.write("runtime.placement", 0, identity);
            else if (!Arrays.equals(identity, stored.bytes())) throw new IOException("Different home cluster or execution mode");
            return null;
        });
    }

    MysqlRuns runs(Integrations directory) {
        return new MysqlRuns(connections, queue, state, catalog, directory);
    }

    @Override public void close() throws IOException { catalog.close(); }
}
