package kumo;

import com.fasterxml.jackson.databind.ObjectMapper;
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
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Map<String, String> ASSETS = Map.of(
            "/", "text/html", "/app.css", "text/css", "/app.js", "text/javascript");

    public static void main(String[] args) throws IOException, InterruptedException {
        int port = 8787;
        Path data = Path.of(".kumo-java-demo");
        for (int i = 0; i < args.length; i += 2) {
            if (i + 1 == args.length) throw new IllegalArgumentException("Missing option value");
            switch (args[i]) {
                case "--port" -> port = Integer.parseInt(args[i + 1]);
                case "--data" -> data = Path.of(args[i + 1]);
                default -> throw new IllegalArgumentException("Expected --port or --data");
            }
        }

        Files.createDirectories(data);
        try (var channel = FileChannel.open(data.resolve("case.lock"),
                     StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var lock = channel.tryLock();
             var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            if (lock == null) throw new IOException("Demo directory is already in use");
            var demo = System.getenv("KUMO_ACCESS_FILE") == null ? new Demo(data) : null;
            var access = LocalAccess.open(data);
            var server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
            String host = "127.0.0.1:" + server.getAddress().getPort();
            server.setExecutor(executor);
            server.createContext("/", exchange -> handle(exchange, host, demo, access));
            var stopped = new CountDownLatch(1);
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                server.stop(0);
                access.book.shutdown();
                stopped.countDown();
            }));
            server.start();
            System.out.println("http://" + host);
            stopped.await();
        }
    }

    private static void handle(HttpExchange exchange, String host, Demo demo, Access access) throws IOException {
        try (exchange) {
            var response = exchange.getResponseHeaders();
            response.set("Cache-Control", "no-store");
            response.set("X-Content-Type-Options", "nosniff");
            response.set("Content-Security-Policy", "default-src 'self'; frame-ancestors 'none'; base-uri 'none'");
            var headers = exchange.getRequestHeaders();
            if (!List.of(host).equals(headers.get("Host"))) {
                problem(exchange, 403, "禁止访问");
                return;
            }

            String method = exchange.getRequestMethod();
            String path = exchange.getRequestURI().getPath();
            if (demo != null && "GET".equals(method) && ASSETS.containsKey(path)) {
                String resource = "/web" + (path.equals("/") ? "/index.html" : path);
                try (var stream = Main.class.getResourceAsStream(resource)) {
                    if (stream == null) problem(exchange, 404, "未找到页面资源");
                    else send(exchange, 200, ASSETS.get(path), stream.readAllBytes());
                }
                return;
            }

            var origins = headers.get("Origin");
            var sites = headers.get("Sec-Fetch-Site");
            if ((origins != null && !origins.equals(List.of("http://" + host)))
                    || (sites != null && (sites.size() != 1 || "cross-site".equalsIgnoreCase(sites.getFirst())))) {
                problem(exchange, 403, "禁止跨站访问");
                return;
            }

            if (demo == null && (path.equals("/runs") || path.startsWith("/runs/"))) {
                access.handle(exchange);
                return;
            }
            if (demo == null) {
                problem(exchange, 404, "未找到接口");
                return;
            }
            String action = "";
            String caseId = null;
            int version = 0;
            if ("POST".equals(method)) {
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
                reply = demo.request(method, path, action, version, caseId);
            } catch (IOException failed) {
                problem(exchange, 500, "保存失败");
                return;
            }
            send(exchange, reply.status(), "application/json", JSON.writeValueAsBytes(reply.body()));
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

    private static void problem(HttpExchange exchange, int code, String message) throws IOException {
        send(exchange, code, "application/json", JSON.writeValueAsBytes(Map.of("error", message)));
    }

    private static void send(HttpExchange exchange, int code, String type, byte[] bytes) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", type + "; charset=utf-8");
        exchange.sendResponseHeaders(code, bytes.length);
        exchange.getResponseBody().write(bytes);
    }
}
