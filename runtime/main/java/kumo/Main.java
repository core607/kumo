package kumo;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.annotation.JsonUnwrapped;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;

public final class Main {
    // Demo snapshots also back management views. Filter internal placement from every public case/run response.
    @com.fasterxml.jackson.annotation.JsonIgnoreProperties("dispatch")
    private interface PublicRun {}
    @com.fasterxml.jackson.annotation.JsonIgnoreProperties("target")
    private interface PublicPin {}
    private static final ObjectMapper JSON = new ObjectMapper().addMixIn(Demo.Run.class, PublicRun.class)
            .addMixIn(Registry.Pin.class, PublicPin.class);
    record View(@JsonUnwrapped Demo.Snapshot snapshot, String location, String provider) {}
    private static final Map<String, String> ASSETS = Map.of(
            "/", "text/html", "/app.css", "text/css", "/app.js", "text/javascript",
            "/admin/", "text/html", "/admin/start.js", "text/javascript",
            "/console.js", "text/javascript", "/console.css", "text/css");

    public static void main(String[] args) throws IOException, InterruptedException {
        int port = 8787;
        Path data = Path.of(".kumo-java-demo");
        String provider = System.getenv().getOrDefault("KUMO_PROVIDER", "offline");
        String python = System.getProperty("os.name").startsWith("Windows") ? "python" : "python3";
        for (int i = 0; i < args.length; i += 2) {
            // The container appends the command to its fixed --port and --data options.
            if (i + 1 == args.length && args[i].equals("--migrate")) {
                MysqlMigrations.prepare(System.getenv(), true);
                System.out.println("Kumo MySQL migrations complete");
                return;
            }
            if (i + 1 == args.length) throw new IllegalArgumentException("Missing option value");
            switch (args[i]) {
                case "--port" -> port = Integer.parseInt(args[i + 1]);
                case "--data" -> data = Path.of(args[i + 1]);
                case "--provider" -> provider = args[i + 1];
                case "--python" -> python = args[i + 1];
                default -> throw new IllegalArgumentException("Unknown demo option");
            }
        }

        if (System.getenv("KUMO_ACCESS_FILE") != null) {
            LocalAccess.serve(data, port);
            return;
        }
        provider = provider(provider, System.getenv());
        var ingress = IngressAccess.from(System.getenv());
        boolean cluster = "kubernetes".equals(System.getenv("KUMO_EXECUTION"));
        String bind = System.getenv().getOrDefault("KUMO_BIND", cluster && ingress != null ? "0.0.0.0" : "127.0.0.1");
        if (!List.of("127.0.0.1", "0.0.0.0").contains(bind)) throw new IllegalArgumentException("Invalid KUMO_BIND");
        if (bind.equals("0.0.0.0") && ingress == null) throw new IllegalArgumentException("Configure HTTPS access first");
        if (cluster && !bind.equals("0.0.0.0") && ingress != null)
            throw new IllegalArgumentException("Remove KUMO_BIND: cluster binding follows the configured access mode");
        Files.createDirectories(data);
        try (var channel = FileChannel.open(data.resolve("case.lock"),
                     StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var lock = channel.tryLock();
             var executor = Executors.newVirtualThreadPerTaskExecutor();
             var shared = MysqlRuntime.open(data, System.getenv())) {
            if (lock == null) throw new IOException("Demo directory is already in use");
            var execution = execution(provider, python);
            var registry = new Registry(data, execution);
            registry.workers = new WorkerDispatch(data, registry, execution, python, System.getenv());
            var monitor = Thread.startVirtualThread(() -> {
                while (!Thread.currentThread().isInterrupted()) {
                    registry.workers.clusters.refresh();
                    try { Thread.sleep(60_000); }
                    catch (InterruptedException stopped) { break; }
                }
            });
            var sample = new ExampleAccess(registry);
            var integrations = new Integrations(data, registry, execution, sample, shared);
            sample.connect(integrations);
            var demo = new Demo(data, execution, registry, sample, shared == null ? null : new MysqlDemo(shared, "fixed"));
            var direct = new Invocations(data, execution, registry);
            var state = shared == null ? null : shared.state();
            var accounts = new Accounts(data, System.getenv("KUMO_ADMIN_PASSWORD"), state);
            var console = new ConsoleApi(execution, registry, new RunIndex(demo), direct, integrations,
                    new ConsoleLogin(accounts, ingress), new AuditLog(data, state),
                    shared == null && ingress == null && !cluster && bind.equals("127.0.0.1"));
            var server = HttpServer.create(new InetSocketAddress(bind, port), 0);
            String host = "127.0.0.1:" + server.getAddress().getPort();
            server.setExecutor(executor);
            boolean forwarded = bind.equals("0.0.0.0") || execution.location().equals("kubernetes");
            server.createContext("/", exchange -> {
                if (shared != null) {
                    try {
                        shared.catalog().refresh();
                        var url = exchange.getRequestURI().getPath();
                        if (url.contains("/api/") || url.contains("/runs")) {
                            demo.refresh();
                        }
                    }
                    catch (IOException | RuntimeException unavailable) {
                        try (exchange) { problem(exchange, 503, "共享配置暂时不可用"); }
                        return;
                    }
                }
                handle(exchange, forwarded ? null : host, ingress, demo, execution, console);
            });
            var stopped = new CountDownLatch(1);
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                monitor.interrupt();
                registry.shutdown();
                integrations.access.book.shutdown();
                server.stop(0);
                direct.shutdown();
                demo.shutdown();
                stopped.countDown();
            }));
            if (integrations.access.book instanceof MysqlRuns ledger) ledger.start();
            server.start();
            System.out.println(ingress == null ? "http://" + host : ingress.address());
            stopped.await();
        }
    }

    private static Execution execution(String provider, String python) throws IOException {
        String location = System.getenv().getOrDefault("KUMO_EXECUTION", "local");
        if (location.equals("kubernetes")) {
            int deadline = Integer.parseInt(System.getenv().getOrDefault("KUMO_JOB_TIMEOUT_SECONDS", "240"));
            int limit = Integer.parseInt(System.getenv().getOrDefault("KUMO_MAX_JOBS", "2"));
            return new Execution(location, provider, new JobTransport(provider, System.getenv("KUMO_WORKER_IMAGE"), deadline, limit));
        }
        if (!location.equals("local")) throw new IllegalArgumentException("Unknown KUMO_EXECUTION");
        return BuiltinHarness.local(provider, python, System.getenv());
    }

    static String provider(String name, Map<String,String> env) {
        if (!"auto".equals(name)) return name;
        long configured = List.of("KUMO_MODEL_URL", "KUMO_MODEL_ID", "KUMO_MODEL_KEY").stream()
                .filter(key -> !env.getOrDefault(key, "").isEmpty()).count();
        if (configured == 0) return "python-probe";
        if (configured != 3) throw new IllegalArgumentException("Set KUMO_MODEL_URL, KUMO_MODEL_ID and KUMO_MODEL_KEY together");
        return BuiltinHarness.provider(false);
    }

    static boolean validHost(String expected, String actual) {
        if (expected != null) return expected.equals(actual);
        // Port forwarding may use a different local port. Do not accept arbitrary DNS names.
        return actual != null && actual.matches("(127[.]0[.]0[.]1|localhost)(:[1-9][0-9]{0,4})?");
    }

    private static void handle(HttpExchange exchange, String expected, IngressAccess ingress,
                               Demo demo, Execution execution, ConsoleApi console) throws IOException {
        try (exchange) {
            var response = exchange.getResponseHeaders();
            response.set("Cache-Control", "no-store");
            response.set("X-Content-Type-Options", "nosniff");
            response.set("Content-Security-Policy", "default-src 'self'; frame-ancestors 'none'; base-uri 'none'");
            var headers = exchange.getRequestHeaders();
            String host = headers.getFirst("Host");
            if (ingress == null && (!validHost(expected, host) || headers.get("Host").size() != 1)) {
                problem(exchange, 403, "禁止访问");
                return;
            }

            String method = exchange.getRequestMethod();
            String path = ingress == null ? exchange.getRequestURI().getPath() : ingress.route(exchange);
            if (path == null) return;
            if ("GET".equals(method) && "/admin".equals(path)) {
                response.set("Location", "./admin/");
                exchange.sendResponseHeaders(308, -1);
                return;
            }
            if ("GET".equals(method) && ASSETS.containsKey(path)) {
                String resource = "/web" + path + (path.endsWith("/") ? "index.html" : "");
                try (var stream = Main.class.getResourceAsStream(resource)) {
                    if (stream == null) problem(exchange, 404, "未找到页面资源");
                    else send(exchange, 200, ASSETS.get(path), stream.readAllBytes());
                }
                return;
            }

            var origins = headers.get("Origin");
            var sites = headers.get("Sec-Fetch-Site");
            String origin = ingress == null ? "http://" + host : ingress.origin();
            if ((ingress != null && method.equals("POST") && origins == null)
                    || (origins != null && !origins.equals(List.of(origin)))
                    || (sites != null && (sites.size() != 1 || "cross-site".equalsIgnoreCase(sites.getFirst())))) {
                problem(exchange, 403, "禁止跨站访问");
                return;
            }

            if (path.equals("/api/access/runs") || path.startsWith("/api/access/runs/")
                    || ingress == null && headers.containsKey("Authorization")
                    && (path.equals("/runs") || path.startsWith("/runs/"))) {
                console.integrations().access.handle(exchange, path.replaceFirst("^/api/access/", "/"));
                return;
            }

            String action = "";
            String caseId = null;
            int version = 0;
            boolean managed = path.equals(ConsoleApi.ROOT) || path.startsWith(ConsoleApi.ROOT + "/");
            if (managed && (headers.containsKey("X-Kumo-Authorization") || headers.getOrDefault("Authorization", List.of())
                    .stream().anyMatch(value -> value.regionMatches(true, 0, "Bearer ", 0, 7)))) {
                problem(exchange, 403, "应用凭证不能用于管理接口");
                return;
            }
            if (!managed && "POST".equals(method)) {
                try {
                    var fields = form(exchange);
                    action = fields.get("action");
                    caseId = fields.get("caseId");
                    version = Integer.parseInt(fields.get("version"));
                } catch (IllegalArgumentException invalid) {
                    problem(exchange, 400, "需要一个操作和一个版本号");
                    return;
                }
            }
            Demo.Reply reply;
            try {
                reply = managed ? console.request(exchange, path)
                        : demo.request(method, path, action, version, caseId);
            } catch (Registry.Conflict conflict) {
                problem(exchange, 409, conflict.getMessage());
                return;
            } catch (IOException failed) {
                problem(exchange, 500, "保存失败");
                return;
            }
            var body = reply.body() instanceof Demo.Snapshot state
                    ? new View(state, execution.location(), console.registry().workers.provider()) : reply.body();
            send(exchange, reply.status(), "application/json", JSON.writeValueAsBytes(body));
        }
    }

    private static Map<String, String> form(HttpExchange exchange) throws IOException {
        var types = exchange.getRequestHeaders().get("Content-Type");
        if (types == null || types.size() != 1 || exchange.getRequestURI().getRawQuery() != null
                || !types.getFirst().split(";", 2)[0].trim().equalsIgnoreCase("application/x-www-form-urlencoded")) {
            throw new IllegalArgumentException();
        }
        byte[] body = exchange.getRequestBody().readNBytes(513);
        if (body.length > 512) throw new IllegalArgumentException();
        var fields = new HashMap<String, String>();
        for (String field : new String(body, StandardCharsets.UTF_8).split("&", -1)) {
            String[] pair = field.split("=", 2);
            if (pair.length != 2) throw new IllegalArgumentException();
            String key = URLDecoder.decode(pair[0], StandardCharsets.UTF_8);
            String value = URLDecoder.decode(pair[1], StandardCharsets.UTF_8);
            if (fields.putIfAbsent(key, value) != null) throw new IllegalArgumentException();
        }
        if (fields.size() != (fields.containsKey("caseId") ? 3 : 2) || !fields.containsKey("action")
                || !fields.getOrDefault("version", "").matches("[012]")) {
            throw new IllegalArgumentException();
        }
        return fields;
    }

    static void problem(HttpExchange exchange, int code, String message) throws IOException {
        send(exchange, code, "application/json", JSON.writeValueAsBytes(Map.of("error", message)));
    }

    private static void send(HttpExchange exchange, int code, String type, byte[] bytes) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", type + "; charset=utf-8");
        exchange.sendResponseHeaders(code, bytes.length);
        exchange.getResponseBody().write(bytes);
    }
}
