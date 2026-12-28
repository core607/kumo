package kumo;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.io.FilterInputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

class ConsoleSessionTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final String secret = LocalAuthenticationProvider.randomToken();
    private final HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
    private final ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor();
    private final CountDownLatch reading = new CountDownLatch(1), resume = new CountDownLatch(1);
    @TempDir Path data;
    private HttpServer server;
    private String base;
    private Registry registry;

    @BeforeEach
    void start() throws IOException {
        var login = new ConsoleLogin(new Accounts(data, secret), null);
        registry = new Registry(data, Execution.offline(), Map.of());
        var api = new ConsoleApi(Execution.offline(), registry, null, null, null, login, new AuditLog(data), false);
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(pool);
        server.createContext(ConsoleApi.ROOT, exchange -> {
            try (exchange) {
                String path = exchange.getRequestURI().getPath();
                if (path.endsWith("/environments")) {
                    exchange.setStreams(new FilterInputStream(exchange.getRequestBody()) {
                        @Override public byte[] readNBytes(int length) throws IOException {
                            reading.countDown();
                            try {
                                if (!resume.await(10, TimeUnit.SECONDS)) throw new IOException("Body timeout");
                            } catch (InterruptedException stop) {
                                Thread.currentThread().interrupt();
                                throw new IOException(stop);
                            }
                            return super.readNBytes(length);
                        }
                    }, null);
                }
                var reply = api.request(exchange, path);
                var bytes = JSON.writeValueAsBytes(reply.body());
                exchange.sendResponseHeaders(reply.status(), bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        server.start();
        base = "http://127.0.0.1:" + server.getAddress().getPort() + ConsoleApi.ROOT;
    }

    @AfterEach
    void close() {
        resume.countDown();
        server.stop(0);
        client.close();
        pool.close();
    }

    private HttpResponse<String> send(String route, String cookie, Object body, int status) throws Exception {
        var request = HttpRequest.newBuilder(URI.create(base + route)).timeout(Duration.ofSeconds(15));
        if (cookie != null) request.header("Cookie", cookie);
        if (body != null) request.header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(JSON.writeValueAsBytes(body)));
        var response = client.send(request.build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(status, response.statusCode());
        return response;
    }

    private String login(String name) throws Exception {
        var response = send("/auth/login", null, Map.of("username", name, "password", secret), 200);
        assertEquals(Set.of("username", "name", "permissions"), JSON.readTree(response.body()).propertyStream()
                .map(Map.Entry::getKey).collect(java.util.stream.Collectors.toSet()));
        return response.headers().firstValue("Set-Cookie").orElseThrow().split(";", 2)[0];
    }

    @Test
    void loginCannotCreateACookieWhenTheAuditAppendFails() throws Exception {
        Files.createDirectory(data.resolve("audit/1.json"));
        var failed = send("/auth/login", null, Map.of("username", "admin", "password", secret), 500);
        assertTrue(failed.headers().allValues("Set-Cookie").isEmpty());
        Files.delete(data.resolve("audit/1.json"));
        send("/auth/session", login("admin"), null, 200);
    }

    @Test
    void delegatedManagerCannotResetOwnPasswordEvenWhenKeepingTheSameRole() throws Exception {
        String root = login("admin");
        var role = send("/roles", root, Map.of("id", "", "name", "人员管理", "version", 0,
                "permissions", List.of("users.view", "users.edit")), 200);
        var member = new HashMap<>(Map.<String,Object>of("username", "manager", "name", "经理",
                "role", JSON.readTree(role.body()).get("id").asText(), "department", "研发",
                "enabled", true, "password", secret, "version", 0));
        send("/users", root, member, 200);
        String cookie = login("manager");
        member.put("version", 1);
        member.put("password", LocalAuthenticationProvider.randomToken());
        send("/users", cookie, member, 403);
        send("/auth/session", cookie, null, 200);
        send("/auth/password", cookie, Map.of("currentPassword", secret, "newPassword", member.get("password")), 200);
        send("/auth/session", cookie, null, 401);
    }

    @Test
    void loggedOutRequestCannotCommitAfterItsBodyIsReleased() throws Exception {
        String cookie = login("admin");
        var pending = pool.submit(() -> send("/environments", cookie,
                Map.of("id", "other", "name", "试验", "version", 0, "timeoutSeconds", 1), 401));
        assertTrue(reading.await(5, TimeUnit.SECONDS));
        send("/auth/logout", cookie, Map.of(), 200);
        resume.countDown();
        pending.get(10, TimeUnit.SECONDS);
        assertTrue(registry.versions("environments", "other").isEmpty());
    }

    @Test
    void restoringPermissionsDoesNotRestoreOldSessions() throws Exception {
        String root = login("admin");
        var role = new HashMap<>(Map.<String,Object>of("id", "", "name", "审计", "version", 0,
                "permissions", List.of("audit.view")));
        String id = JSON.readTree(send("/roles", root, role, 200).body()).get("id").asText();
        send("/users", root, Map.of("username", "auditor", "name", "审计员", "role", id,
                "department", "", "enabled", true, "password", secret, "version", 0), 200);
        String cookie = login("auditor");
        role.put("id", id);
        role.put("version", 1);
        role.put("permissions", List.of());
        send("/roles", root, role, 200);
        role.put("version", 2);
        role.put("permissions", List.of("audit.view"));
        send("/roles", root, role, 200);
        send("/audit/search", cookie, Map.of(), 401);
        send("/audit/search", login("auditor"), Map.of(), 200);
    }
}
