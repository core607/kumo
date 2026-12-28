package kumo;

import java.io.IOException;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static java.nio.charset.StandardCharsets.UTF_8;
import static kumo.Access.JSON;
import static kumo.MysqlStateIT.replica;
import static org.junit.jupiter.api.Assertions.*;

class MysqlCatalogIT {
    private static final Map<String,String> ENV = Map.of("KUMO_MOCK", "1",
            "KUMO_CREDENTIAL_KEY", Base64.getEncoder().encodeToString(new byte[32]));
    @TempDir Path first;
    @TempDir Path second;

    @Test void aSharedServerMustUseTheSameHomeCluster() throws Exception {
        var database = replica("placement");
        var env = Map.of("KUMO_EXECUTION", "kubernetes", "KUBERNETES_SERVICE_HOST", "192.0.2.1");
        for (var dir : List.of(first, second)) {
            Files.writeString(dir.resolve("token"), UUID.randomUUID().toString());
            Files.writeString(dir.resolve("namespace"), "workers");
            Files.writeString(dir.resolve("ca.crt"), "ca-a");
            MysqlRuntime.checkPlacement(database, env, dir);
        }
        Files.writeString(second.resolve("ca.crt"), "ca-b");
        assertThrows(IOException.class, () -> MysqlRuntime.checkPlacement(database, env, second));
        assertThrows(IOException.class, () -> MysqlRuntime.checkPlacement(database, Map.of(), first));
    }

    private static Registry registry(Path path) throws IOException {
        var execution = Execution.offline();
        var registry = new Registry(path, execution, ENV);
        registry.workers = new WorkerDispatch(path, registry, execution, "python", ENV);
        return registry;
    }

    private static Integrations integrations(Path path, Registry registry) throws IOException {
        return new Integrations(path, registry, Execution.offline(), new ExampleAccess(registry));
    }

    @Test void deploymentKeyIsRequiredAndMustMatchTheInstallation() throws Exception {
        var database = replica("credentials");
        assertThrows(IOException.class, () -> new MysqlCatalog(first, database, Map.of()));
        try (var ignored = new MysqlCatalog(first, database, ENV)) {
            assertThrows(IOException.class, () -> new MysqlCatalog(first, database, ENV));
            var other = Base64.getEncoder().encodeToString("1".repeat(32).getBytes(UTF_8));
            assertThrows(IOException.class, () -> new MysqlCatalog(second, database, Map.of("KUMO_CREDENTIAL_KEY", other)));
            assertFalse(Files.exists(second.resolve("credentials.key")));
        }
        try (var ignored = new MysqlCatalog(first, database, ENV)) {
            assertFalse(Files.exists(first.resolve("credentials.check")));
        }
    }

    @Test void competingInitializersAndStaleWritesUseOneRevisionAcrossResources() throws Exception {
        var one = replica("catalog");
        var two = replica("catalog");
        var queue = new MysqlQueue(MysqlStateIT::connect);
        Files.writeString(second.resolve("engines.json"), "ignored-local-file");
        try (var a = new MysqlCatalog(first, one, ENV); var b = new MysqlCatalog(second, two, ENV);
             var pool = Executors.newFixedThreadPool(2)) {
            var pending = pool.submit(() -> registry(first));
            var right = registry(second);
            var left = pending.get(10, TimeUnit.SECONDS);
            var appA = integrations(first, left);
            var appB = integrations(second, right);
            a.refresh();
            b.refresh();
            assertEquals(left.current(), right.current());
            assertEquals(a.version(), b.version());
            assertEquals(1, queue.capacity("default").version());
            assertEquals(2, queue.capacity("default").applications().get("sample").limit());

            long original = b.version();
            var agent = left.publish("", 0, "文档", "示例", null, true, null, null, null, "admin", "builtin");
            var engine = JSON.createObjectNode().put("id", "").put("version", 0).put("name", "引擎")
                    .put("image", "worker:1").put("enabled", true);
            assertThrows(Registry.Conflict.class, () -> right.engines.publish(engine, false, false));
            assertThrows(Registry.Conflict.class, () -> two.transaction(tx -> { b.ensureCurrent(tx); return null; }));
            b.refresh();
            assertEquals(agent, right.current().agents().getLast());
            assertThrows(Registry.Conflict.class, () -> two.transaction(tx -> { b.ensureCurrent(tx, original); return null; }));
            two.transaction(tx -> { b.ensureCurrent(tx, b.version()); return null; });
            right.engines.publish(engine, false, false);
            right.publish(new ResourcePolicy(0, 1, "", List.of(), List.of(), List.of()));
            var apps = new ArrayList<>(appB.config().applications());
            apps.add(new Access.App("partner", "KUMO_CLIENT_PARTNER", true, 1, List.of(), null));
            appB.publish(JSON.valueToTree(new Integrations.Config(0, apps)));
            right.workers.skills.publish(JSON.createObjectNode().put("id", "editor").put("version", "1")
                    .put("text", "校验").put("revision", 0).put("action", "create"), Set.of());
            var model = right.workers.models.publish(JSON.createObjectNode().put("id", "").put("version", 0)
                    .put("action", "save").put("name", "本地服务").put("url", "http://127.0.0.1:1/v1")
                    .put("apiKey", "synthetic-model").put("modelId", "demo").put("thinking", "high")
                    .put("contextLength", 0).put("maxOutputTokens", 0).put("enabled", false)
                    .put("supportsToolCall", true), Set.of()).items().getFirst();
            right.workers.models.publish(JSON.createObjectNode().put("action", "activateDefault")
                    .put("id", model.id()).put("version", model.version()), Set.of());
            right.workers.refresh();
            var system = JSON.valueToTree(right.workers.systems.handle("/systems", JSON.createObjectNode()
                    .put("action", "save").put("id", "").put("version", 0).put("enabled", true)
                    .put("name", "目录").put("code", "editor").put("description", "")
                    .put("directoryUrl", "http://127.0.0.1:1/projects").put("detailUrl", "http://127.0.0.1:1/detail"),
                    appB.config().applications(), 1, (agentId, environment) -> {}));
            a.refresh();
            assertEquals(right.engines.list(), left.engines.list());
            assertEquals(appB.config(), appA.config());
            assertEquals(1, left.snapshot().policy().concurrency());
            assertEquals(right.workers.skills.view(), left.workers.skills.view());
            assertEquals(right.capabilities.view, left.capabilities.view);
            assertEquals("synthetic-model", left.workers.models.environment(model.id(), 2).get("KUMO_MODEL_KEY"));
            String token = system.path("apiKey").asText();
            assertFalse(token.isEmpty());
            assertNotNull(appA.managed("Bearer " + token));
            assertFalse(new String(one.read("systems.json").bytes(), UTF_8).contains(token));
            assertFalse(new String(one.read("models.json").bytes(), UTF_8).contains("synthetic-model"));
            assertEquals("ignored-local-file", Files.readString(second.resolve("engines.json")));
            assertFalse(Files.exists(first.resolve("registry.json")));
            assertFalse(Files.exists(second.resolve("models.json")));
            quotasAndConfigurationCommitTogether(a, b, left, right, queue);
        }
    }

    private static void quotasAndConfigurationCommitTogether(MysqlCatalog a, MysqlCatalog b, Registry left,
            Registry right, MysqlQueue queue) throws Exception {
        var envs = left.workers.environments;
        var apps = Map.of("sample", "内置");
        var spec = envs.list().getFirst();
        ObjectNode change = JSON.valueToTree(spec);
        ((ObjectNode) change.path("allocations")).put("sample", 0);
        queue.submit(new MysqlQueue.NewBatch("sample", "test", "request", "demo",
                List.of(new MysqlQueue.NewTask("default", "fixture"))));
        var lease = queue.claim("worker", Duration.ofSeconds(30)).lease();
        long prior = a.version();
        assertThrows(Registry.Conflict.class, () -> envs.handle("/execution-environments", change, apps, List.of()));
        assertEquals(prior, a.version());
        assertEquals(1, queue.capacity("default").version());
        assertEquals(spec, envs.list().getFirst());
        b.refresh();
        assertEquals(spec, right.workers.environments.list().getFirst());
        assertTrue(queue.finish(lease, "succeeded", "done"));
        envs.handle("/execution-environments", change, apps, List.of());
        assertEquals(2, queue.capacity("default").version());
        assertEquals(0, queue.capacity("default").applications().get("sample").limit());
        b.refresh();
        assertEquals(2, right.workers.environments.list().getFirst().version());
        assertThrows(Registry.Conflict.class, () -> right.workers.environments.pin("default", "sample"));

        change.put("id", "").put("version", 0).put("name", "临时环境");
        envs.handle("/execution-environments", change, apps, List.of());
        String id = envs.list().getLast().id();
        assertEquals(1, queue.capacity(id).version());
        envs.handle("/execution-environments/delete", JSON.createObjectNode().put("id", id).put("version", 1), apps, List.of());
        assertEquals(0, queue.capacity(id).total());
        b.refresh();
        assertEquals(1, right.workers.environments.list().size());
    }

    @Test void competingPublicationsRejectTheLoserAndFailedRefreshBlocksWritesUntilRetry() throws Exception {
        var one = replica("race");
        var two = replica("race");
        try (var a = new MysqlCatalog(first, one, ENV); var b = new MysqlCatalog(second, two, ENV);
             var pool = Executors.newFixedThreadPool(2)) {
            var left = new EngineCatalog(first, "worker:1");
            var right = new EngineCatalog(second, "worker:2");
            assertEquals(left.list(), right.list());
            var barrier = new CyclicBarrier(2);
            List<Future<Boolean>> results = new ArrayList<>();
            for (var engines : List.of(left, right)) results.add(pool.submit(() -> {
                var body = JSON.createObjectNode().put("id", "").put("version", 0).put("name", "引擎")
                        .put("image", "worker:2").put("enabled", true);
                barrier.await(5, TimeUnit.SECONDS);
                try { engines.publish(body, false, false); return true; }
                catch (Registry.Conflict expected) { return false; }
            }));
            boolean leftWon = results.getFirst().get(10, TimeUnit.SECONDS);
            assertNotEquals(leftWon, results.getLast().get(10, TimeUnit.SECONDS));
            var stale = leftWon ? b : a;
            var db = leftWon ? two : one;
            var target = leftWon ? right : left;
            var fail = new AtomicBoolean(true);
            MysqlCatalog.onRefresh(leftWon ? second : first, () -> {
                if (fail.getAndSet(false)) throw new IOException("Simulated refresh failure");
            });
            assertThrows(IOException.class, stale::refresh);
            assertThrows(Registry.Conflict.class, () -> db.transaction(tx -> { stale.ensureCurrent(tx); return null; }));
            var body = JSON.createObjectNode().put("id", "").put("version", 0).put("name", "另一个")
                    .put("image", "worker:3").put("enabled", true);
            assertThrows(Registry.Conflict.class, () -> target.publish(body, false, false));
            stale.refresh();
            assertEquals(left.list(), right.list());
            assertEquals(2, target.list().size());
            target.publish(body, false, false);
        }
    }

    @Test void clusterDisablePropagatesWithoutSharingTheMountedToken() throws Exception {
        Path account = Files.createDirectory(first.resolve("fixture-mount"));
        Files.writeString(account.resolve("ca.crt"), "ca");
        Files.writeString(account.resolve("token"), "fixture-mounted-token");
        Files.writeString(account.resolve("namespace"), "jobs");
        var local = Map.of("KUBERNETES_SERVICE_HOST", "127.0.0.1");
        var on = replica("cluster");
        try (var a = new MysqlCatalog(first, on, ENV); var b = new MysqlCatalog(second, replica("cluster"), ENV)) {
            var left = new ClusterCatalog(first, new CredentialStore(first, ENV), account, local, List.of("unused"));
            var right = new ClusterCatalog(second, new CredentialStore(second, ENV), account, local, List.of("unused"));
            var entry = left.list().getFirst();
            assertEquals(1, right.pin(entry.id()).version());
            left.handle("/clusters", JSON.createObjectNode().put("id", entry.id()).put("name", entry.name())
                    .put("version", 1).put("enabled", false), List.of());
            b.refresh();
            assertEquals(2, right.list().getFirst().version());
            assertThrows(Registry.Conflict.class, () -> right.pin(entry.id()));
            assertFalse(new String(on.read("clusters.json").bytes(), UTF_8).contains("fixture-mounted-token"));
        }
    }

    @Test void sharedMcpAuthorizationReloadsWithTheOriginalSealedCredentials() throws Exception {
        var server = new McpCatalogTest();
        server.start();
        try (var a = new MysqlCatalog(first, replica("mcp"), ENV);
             var b = new MysqlCatalog(second, replica("mcp"), ENV)) {
            var left = new McpCatalog(first, ENV);
            var right = new McpCatalog(second, ENV);
            var service = left.publish(server.draft(), Set.of()).items().getFirst();
            b.refresh();
            var key = service.id() + ".read";
            var pins = right.pin(List.of(key));
            assertEquals("fixture", JSON.readTree(right.environment(List.of(key), pins)
                    .get("KUMO_MCP_CONFIG")).get(key).get("token").asText());
            var changed = server.draft().put("id", service.id()).put("version", 1).put("token", "");
            changed.putArray("allowed");
            left.publish(changed, Set.of());
            b.refresh();
            assertThrows(Registry.Conflict.class, () -> right.environment(List.of(key), pins));
        } finally { server.stop(); }
    }

    @Test void sharedAuditSnapshotDoesNotMoveDuringConcurrentAppendsOrExposeSecrets() throws Exception {
        var db = replica("audit");
        var a = new AuditLog(first, db);
        var b = new AuditLog(second, replica("audit"));
        try (var pool = Executors.newFixedThreadPool(2)) {
            var futures = new ArrayList<Future<?>>();
            for (var log : List.of(a, b)) futures.add(pool.submit(() -> {
                for (int i = 0; i < 12; i++) log.append("operator", "配置", "编辑", "demo", 200,
                        Map.of("password", "sensitive"), Map.of("credentialChanged", "true"));
                return null;
            }));
            for (var task : futures) task.get(10, TimeUnit.SECONDS);
        }
        var filters = JSON.createObjectNode().put("actor", "operator");
        var page = JSON.valueToTree(b.page(filters));
        assertEquals(24, page.path("total").asInt());
        assertEquals(20, page.path("items").size());
        assertFalse(new String(db.read("audit.1").bytes(), UTF_8).contains("sensitive"));
        a.append("operator", "系统", "启用", "demo", 200, Map.of(), Map.of());
        var rest = JSON.valueToTree(b.page(filters.put("page", 2).put("snapshot", 24)));
        assertEquals(4, rest.path("items").size());
        assertFalse(Files.exists(first.resolve("audit")));
        assertEquals(0, JSON.valueToTree(new AuditLog(first, replica("other")).page(filters.removeAll()))
                .path("total").asInt());
    }
}
