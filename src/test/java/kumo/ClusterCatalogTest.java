package kumo;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

class ClusterCatalogTest {
    private static final String PYTHON = System.getenv().getOrDefault("PYTHON",
            System.getProperty("os.name").startsWith("Windows") ? "python" : "python3");
    private static final String SOURCE = """
            apiVersion: v1
            kind: Config
            preferences: {}
            clusters:
            - name: one
              cluster: {server: https://first.example:6443, certificate-authority-data: Y2E=}
            - name: two
              cluster: {server: https://second.example/cluster/2}
            users:
            - name: initial
              user: {token: example-first-token}
            - name: client
              user: {client-key-data: a2V5, client-certificate-data: Y2VydA==}
            contexts:
            - name: west
              context: {cluster: one, user: initial}
            - name: east
              context: {cluster: two, user: client, namespace: east-jobs}
            current-context: west
            """;
    private static final String STUB = """
            import json, os, sys
            from pathlib import Path
            base = Path(__file__).parent
            mode = (base/'mode').read_text()
            path, cache, timeout, op, route, *args = sys.argv[1:]
            assert path.startswith('--kubeconfig=') and cache.startswith('--cache-dir=')
            assert timeout == '--request-timeout=6s' and 'KUBECONFIG' not in os.environ
            config = Path(path.split('=',1)[1])
            k = json.loads(config.read_text())
            assert len(k['contexts']) == len(k['clusters']) == len(k['users']) == 1
            assert 'example-first-token' not in str(sys.argv)
            with (base/'seen').open('a') as log:
                print(config, file=log)
            if op == 'get':
                assert not args and route == '--raw=/version'
                if mode == 'tls': sys.exit('x509: untrusted example-first-token')
                print(json.dumps(dict(gitVersion='v1.24.17' if mode.startswith('old') else 'v1.32.0')))
            else:
                assert op == 'create' and args == ['-f','-']
                kind = json.load(sys.stdin)['kind']
                if mode.startswith('old'):
                    assert route == '--raw=/apis/authorization.k8s.io/v1/selfsubjectaccessreviews'
                    assert kind == 'SelfSubjectAccessReview'
                    assert k['users'][0]['user']
                    if k['users'][0]['user'].get('token','').startswith('kumo-invalid-control-') and mode == 'old':
                        sys.exit('Unauthorized')
                    print(json.dumps(dict(status=dict(allowed=True))))
                else:
                    assert route == '--raw=/apis/authentication.k8s.io/v1/selfsubjectreviews'
                    assert kind == 'SelfSubjectReview'
                    if mode == 'denied': sys.exit('Unauthorized example-first-token')
                    identity = 'system:anonymous' if mode == 'anonymous' else 'sensitive-user'
                    print(json.dumps(dict(status=dict(userInfo=dict(username=identity,groups=['system:authenticated'])))))
            """;
    @TempDir Path data;
    private Path account;
    private CredentialStore credentials;
    private List<String> cli;
    private ClusterCatalog catalog;

    @BeforeEach void setup() throws Exception {
        var script = Files.writeString(data.resolve("kubectl.py"), STUB);
        cli = List.of(PYTHON, "-I", "-B", script.toString());
        account = data.resolve("account");
        credentials = new CredentialStore(data, Map.of());
        mode("ok");
        catalog = reload(Map.of());
    }

    private ClusterCatalog reload(Map<String, String> env) throws IOException {
        return new ClusterCatalog(data, credentials, account, env, cli);
    }
    private void mode(String value) throws IOException { Files.writeString(data.resolve("mode"), value); }
    private static ObjectNode draft() {
        return Access.JSON.createObjectNode().put("id", "").put("version", 0).put("enabled", true)
                .put("name", "测试集群").put("kubeconfig", SOURCE);
    }
    private static ObjectNode edit(ClusterCatalog.View view) {
        return Access.JSON.createObjectNode().put("id", view.id()).put("version", view.version())
                .put("name", view.name()).put("enabled", view.enabled());
    }
    private ClusterCatalog.View save(ObjectNode body) throws IOException {
        return (ClusterCatalog.View) catalog.handle("/clusters", body, List.of());
    }
    private ClusterCatalog.Health probe(ObjectNode body) throws IOException {
        return (ClusterCatalog.Health) catalog.handle("/clusters/test", body, List.of());
    }
    private void cleaned() throws IOException {
        for (String path : Files.readAllLines(data.resolve("seen"))) assertTrue(Files.notExists(Path.of(path)));
    }

    @Test void externalContextsAreValidatedBeforeAnyProcessStarts() throws Exception {
        var parsed = catalog.handle("/clusters/contexts", draft(), List.of());
        assertEquals(new KubeConfig.Choices(List.of("west", "east"), "west"), parsed);
        var missing = draft().put("kubeconfig", SOURCE.replace("current-context: west", ""));
        assertThrows(IllegalArgumentException.class, () -> save(missing));
        assertThrows(IllegalArgumentException.class, () -> save(draft().put("context", "absent")));
        for (String yaml : List.of(
                SOURCE.replace("https://first", "http://first"), SOURCE.replace("https://first", "https://name@first"),
                SOURCE.replace("https://second.example", "https://second.example?secret="),
                SOURCE.replace("certificate-authority-data: Y2E=", "certificate-authority: /tmp/file"),
                SOURCE.replace("certificate-authority-data: Y2E=", "insecure-skip-tls-verify: true"),
                SOURCE.replace("certificate-authority-data: Y2E=", "proxy-url: https://proxy.example"),
                SOURCE.replace("client-key-data: a2V5", "client-key: /tmp/private"),
                SOURCE.replace("client-key-data: a2V5", "exec: {command: unwanted}"),
                SOURCE.replace("client-key-data: a2V5", "auth-provider: {name: unwanted}"),
                SOURCE.replace("token: example-first-token", "tokenFile: /tmp/token"),
                SOURCE.replace("token: example-first-token", "token: other, token: example-first-token"),
                SOURCE.replace("name: two", "name: one"), SOURCE + "\n---\n{}\n",
                SOURCE.replace("one\n", "&name one\n").replace("cluster: one,", "cluster: *name,"),
                "!!java.net.URL [https://example.invalid]", "a: " + "[".repeat(64) + "]".repeat(64),
                "界".repeat(90000))) {
            var error = assertThrows(IllegalArgumentException.class, () -> save(draft().put("kubeconfig", yaml)));
            assertFalse(error.getMessage().contains("example-first-token"));
        }
        assertTrue(Files.notExists(data.resolve("seen")));
        assertTrue(catalog.list().isEmpty());
    }

    @Test void selectedContextAndPinnedVersionsRemainIsolatedAfterRestart() throws Exception {
        var first = save(draft());
        assertTrue(first.connected());
        assertEquals("west", first.context());
        assertEquals("v1.32.0", first.serverVersion());
        assertEquals(new ClusterCatalog.Pin(first.id(), 1), catalog.pin(first.id()));
        var next = save(edit(first).put("context", "east"));
        assertThrows(Registry.Conflict.class, () -> save(edit(first)));
        String views = Access.JSON.writeValueAsString(catalog.handle("/clusters", null, List.of()));
        String disk = Files.readString(data.resolve("clusters.json"));
        for (String secret : List.of("example-first-token", "a2V5", "sensitive-user", "second.example"))
            assertFalse(views.contains(secret) || disk.contains(secret));
        catalog = reload(Map.of());
        assertNull(catalog.list().getFirst().connected());
        catalog.refresh();
        assertTrue(catalog.list().getFirst().connected());
        Path previous, selected;
        try (var old = catalog.open(first.id(), 1); var target = catalog.open(next.id(), next.version())) {
            previous = old.config();
            selected = target.config();
            assertNotEquals(previous, selected);
            assertTrue(Files.readString(previous).contains("example-first-token"));
            assertFalse(Files.readString(selected).contains("example-first-token"));
            assertTrue(Files.readString(selected).contains("second.example"));
            assertEquals("east-jobs", target.namespace());
            if (selected.getFileSystem().supportedFileAttributeViews().contains("posix"))
                assertEquals(PosixFilePermissions.fromString("r--------"), Files.getPosixFilePermissions(selected));
            else assertTrue((boolean) Files.getAttribute(selected, "dos:readonly"));
        }
        assertTrue(Files.notExists(previous) && Files.notExists(selected));
        mode("denied");
        var down = probe(edit(next));
        assertFalse(down.connected());
        assertFalse(down.message().contains("example-first-token"));
        var disabled = save(edit(next).put("enabled", false));
        assertFalse(disabled.enabled());
        assertThrows(Registry.Conflict.class, () -> catalog.pin(first.id()));
        assertThrows(Registry.Conflict.class, () -> save(edit(disabled).put("enabled", true)));
        assertThrows(Registry.Conflict.class, () -> catalog.handle("/clusters/delete", edit(disabled), List.of("关联环境")));
        catalog.handle("/clusters/delete", edit(disabled), List.of());
        assertTrue(reload(Map.of()).list().isEmpty());
        cleaned();
    }

    @Test void versionAloneNeverEstablishesAuthentication() throws Exception {
        for (String mode : List.of("tls", "anonymous", "denied", "old-anonymous")) {
            mode(mode);
            assertFalse(probe(draft()).connected());
            assertThrows(Registry.Conflict.class, () -> save(draft()));
        }
        assertTrue(catalog.list().isEmpty());
        mode("old");
        assertTrue(probe(draft()).connected());
        cleaned();
    }

    @Test void automaticDiscoveryUsesOnlyTheInjectedMountAndPicksUpTokenRotation() throws Exception {
        var env = Map.of("KUBERNETES_SERVICE_HOST", "192.0.2.1", "KUBERNETES_SERVICE_PORT", "443");
        assertTrue(reload(env).list().isEmpty());
        Files.createDirectory(account);
        Files.writeString(account.resolve("namespace"), "example-jobs\n");
        Files.writeString(account.resolve("token"), "example-token");
        Files.writeString(account.resolve("ca.crt"), "test CA");
        catalog = reload(env);
        var server = catalog.list().getFirst();
        assertTrue(server.builtin());
        assertEquals("example-jobs", server.namespace());
        assertTrue(probe(edit(server)).connected());
        assertThrows(IllegalArgumentException.class, () -> save(edit(server).put("kubeconfig", SOURCE)));
        assertThrows(IllegalArgumentException.class, () -> catalog.handle("/clusters/delete", edit(server), List.of()));
        Files.writeString(account.resolve("token"), "rotated-token");
        try (var handle = catalog.open(server.id(), server.version())) {
            assertTrue(Files.readString(handle.config()).contains("rotated-token"));
        }
        save(edit(server).put("enabled", false));
        assertFalse(reload(env).list().getFirst().enabled());
        assertFalse(Files.readString(data.resolve("clusters.json")).contains("rotated-token"));
        assertTrue(reload(Map.of()).list().isEmpty());
        cleaned();
    }
}
