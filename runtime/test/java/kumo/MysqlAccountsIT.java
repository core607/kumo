package kumo;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.*;
import java.nio.file.*;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

import static java.nio.charset.StandardCharsets.UTF_8;
import static kumo.MysqlStateIT.replica;
import static org.junit.jupiter.api.Assertions.*;

class MysqlAccountsIT {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final String seed = LocalAuthenticationProvider.randomToken();
    @TempDir Path root;
    private HttpServer server;
    private HttpClient client;

    @AfterEach void stop() {
        if (server != null) server.stop(0);
        if (client != null) client.close();
    }

    @Test void firstWriterWinsAndDatabaseModeNeverReadsOrCreatesLocalPasswords() throws Exception {
        var db = replica("bootstrap");
        String other = LocalAuthenticationProvider.randomToken();
        assertThrows(IllegalArgumentException.class, () -> new Accounts(root, "", db));
        var barrier = new CyclicBarrier(2);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var pending = new ArrayList<Future<Accounts>>();
            for (var password : List.of(seed, other)) pending.add(pool.submit(() -> {
                var instance = replica("bootstrap");
                barrier.await(5, TimeUnit.SECONDS);
                return new Accounts(root, password, instance);
            }));
            for (var task : pending) task.get(15, TimeUnit.SECONDS);
        }
        var reopened = new Accounts(root, null, replica("bootstrap"));
        assertNotEquals(reopened.authenticate("admin", seed) != null, reopened.authenticate("admin", other) != null);
        var value = db.read("auth.accounts");
        assertEquals(1, value.version());
        String encoded = new String(value.bytes(), UTF_8);
        assertFalse(encoded.contains(seed) || encoded.contains(other));
        assertFalse(Files.exists(root.resolve("accounts.json")));
        assertFalse(Files.exists(root.resolve("admin-initial-password")));
    }

    private void route(String prefix, Accounts accounts) throws IOException {
        var api = new ConsoleApi(Execution.offline(), null, null, null, null, new ConsoleLogin(accounts, null),
                new AuditLog(root.resolve(prefix)), false);
        server.createContext("/" + prefix + ConsoleApi.ROOT, exchange -> {
            try (exchange) {
                var result = api.request(exchange, exchange.getRequestURI().getPath().substring(prefix.length() + 1));
                var bytes = JSON.writeValueAsBytes(result.body());
                exchange.sendResponseHeaders(result.status(), bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
    }

    private HttpResponse<String> call(String replica, String path, String cookie, Object payload, int expected) throws Exception {
        var uri = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/" + replica + ConsoleApi.ROOT + path);
        var request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(15));
        if (cookie != null) request.header("Cookie", cookie);
        if (payload != null) request.header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(JSON.writeValueAsBytes(payload)));
        var reply = client.send(request.build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(expected, reply.statusCode(), path);
        return reply;
    }

    private String login(String replica, String name, String password) throws Exception {
        var response = call(replica, "/auth/login", null, Map.of("username", name, "password", password), 200);
        return response.headers().firstValue("Set-Cookie").orElseThrow().split(";", 2)[0];
    }

    @Test void oneLoginWorksOnBothControllersAndAllRevocationsPropagate() throws Exception {
        var a = new Accounts(root, seed, replica("http"));
        var b = new Accounts(root, null, replica("http"));
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        route("a", a);
        route("b", b);
        server.start();
        client = HttpClient.newHttpClient();
        String rootCookie = login("a", "admin", seed);
        call("b", "/auth/session", rootCookie, null, 200);
        String bearer = rootCookie.split("=", 2)[1];
        try (var connection = MysqlStateIT.connect(); var sql = connection.createStatement();
             var rows = sql.executeQuery("SELECT digest FROM ks_admin_session WHERE installation='http'")) {
            assertTrue(rows.next());
            assertTrue(MessageDigest.isEqual(MessageDigest.getInstance("SHA-256").digest(bearer.getBytes(UTF_8)), rows.getBytes(1)));
        }
        var other = new Accounts(root, seed, replica("another"));
        assertNull(other.sessions.identity(bearer));

        var role = new HashMap<>(Map.<String,Object>of("id", "", "name", "审计", "version", 0,
                "permissions", List.of("audit.view")));
        String id = JSON.readTree(call("b", "/roles", rootCookie, role, 200).body()).get("id").asText();
        String password = LocalAuthenticationProvider.randomToken();
        var user = new HashMap<>(Map.<String,Object>of("username", "auditor", "name", "审计", "department", "",
                "role", id, "password", password, "enabled", true, "version", 0));
        call("a", "/users", rootCookie, user, 200);
        String first = login("b", "auditor", password);
        call("a", "/audit/search", first, Map.of(), 200);
        call("a", "/auth/logout", first, Map.of(), 200);
        call("b", "/auth/session", first, null, 401);

        String second = login("a", "auditor", password);
        role.put("id", id);
        role.put("version", 1);
        role.put("permissions", List.of());
        call("b", "/roles", rootCookie, role, 200);
        call("a", "/audit/search", second, Map.of(), 401);
        role.put("version", 2);
        role.put("permissions", List.of("audit.view"));
        call("a", "/roles", rootCookie, role, 200);
        call("b", "/auth/session", second, null, 401);

        String third = login("b", "auditor", password);
        String fourth = login("a", "auditor", password);
        String next = LocalAuthenticationProvider.randomToken();
        call("b", "/auth/password", third, Map.of("currentPassword", password, "newPassword", next), 200);
        call("a", "/auth/session", third, null, 401);
        call("b", "/auth/session", fourth, null, 401);
        call("a", "/auth/login", null, Map.of("username", "auditor", "password", password), 401);
        String changed = login("a", "auditor", next);
        user.remove("password");
        user.put("version", 2);
        user.put("enabled", false);
        call("b", "/users", rootCookie, user, 200);
        call("a", "/auth/session", changed, null, 401);
        call("b", "/auth/login", null, Map.of("username", "auditor", "password", next), 401);
    }

    @Test void rateLimitAndDatabaseExpiryCrossControllers() throws Exception {
        var a = new Accounts(root, seed, replica("limits"));
        var b = new Accounts(root, null, replica("limits"));
        for (int i = 0; i < 10; i++) assertTrue((i % 2 == 0 ? a : b).sessions.admit("admin"));
        assertFalse(a.sessions.admit("admin"));
        assertFalse(b.sessions.admit("admin"));
        var identity = a.identity(a.authenticate("admin", seed));
        var cookie = LocalAuthenticationProvider.randomToken();
        assertTrue(a.sessions.issue(null, cookie, identity, 0));
        assertNull(b.sessions.identity(cookie));
        assertTrue(b.sessions.admit("admin"));
    }
}
