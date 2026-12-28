package kumo;

import com.fasterxml.jackson.databind.DeserializationFeature;
import java.io.IOException;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.channels.FileChannel;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import static kumo.Access.*;
import static kumo.RunBook.*;

/** Local contract probes use the same request and event stream as deployed attempts. */
final class LocalAccess {
    record Settings(List<App> applications, List<Pin> agents) implements Directory {
        public Pin bind(String id) {
            return agents.stream().filter(a -> id.equals(a.agentId())).findFirst()
                    .orElseThrow(() -> new Denied(403, "Agent 未发布"));
        }
    }

    static Settings load(Path path) {
        try {
            Settings settings = JSON.readerFor(Settings.class).without(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
                    .readValue(Files.readAllBytes(path));
            validate(settings);
            return settings;
        } catch (IOException | RuntimeException invalid) {
            throw new Denied(503, "接入配置不可用");
        }
    }

    private static void validate(Settings settings) {
        for (var pin : settings.agents) {
            require(pin.agentId().matches("[a-z][a-z0-9_-]{0,39}") && pin.agentVersion() > 0
                    && pin.environmentVersion() > 0 && pin.timeoutSeconds() > 0 && pin.timeoutSeconds() <= 30
                    && (pin.guidance() == null || pin.guidance().length() <= 2000));
            identifier(pin.environmentId());
            require(settings.bind(pin.agentId()) == pin);
        }
        for (var app : settings.applications) {
            identifier(app.id());
            require(app.quota() >= 1 && app.quota() <= 16 && app.credential().matches("KUMO_CLIENT_[A-Z0-9_]{1,48}"));
            require(settings.applications.stream().filter(a -> a.id().equals(app.id())).count() == 1);
            for (var r : app.routes()) {
                identifier(r.projectId());
                identifier(r.node());
                if (r.source() != null) identifier(r.source());
                settings.bind(r.agentId());
                require(app.route(r.projectId(), r.node()) == r);
            }
        }
    }

    static Access open(Path data) throws IOException {
        String config = System.getenv("KUMO_ACCESS_FILE");
        String provider = System.getenv().getOrDefault("KUMO_ACCESS_PROVIDER", "jvm-probe");
        var command = switch (provider) {
            case "jvm-probe" -> List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                    "-cp", System.getProperty("java.class.path"), LocalAccess.class.getName());
            case "python-probe" -> List.of(System.getenv().getOrDefault("KUMO_PYTHON", "python3"),
                    "-I", "-B", "worker/access_probe.py");
            default -> throw new IllegalArgumentException("Unknown KUMO_ACCESS_PROVIDER");
        };
        var env = new HashMap<>(System.getenv());
        env.keySet().removeIf(k -> !Set.of("PATH", "SYSTEMROOT", "TMP", "TEMP", "LANG").contains(k.toUpperCase(Locale.ROOT)));
        var transport = new ProcessTransport(command, Duration.ofSeconds(30), null, env);
        var directory = new Directory() {
            public List<App> applications() { return load(Path.of(config)).applications(); }
            public Pin bind(String agent) { return load(Path.of(config)).bind(agent); }
            public Pin bind(App app, Route route) {
                var settings = load(Path.of(config));
                if (!settings.applications().contains(app)) throw new Denied(409, "接入配置已更新");
                return settings.bind(route.agentId());
            }
        };
        return new Access(directory, new RunBook(data, new Runner() {
            public String location() { return "local"; }
            public String provider() { return provider; }
            public Result run(Work work, Progress progress) {
                if (!progress.admitted()) return Result.failure();
                var pin = work.pin();
                var turns = work.history().stream().map(t -> new Attempt.Turn(t.instruction(), t.output())).toList();
                var input = new Attempt(1, work.runId(), work.attemptId(), pin.agentId(), "invoke", 0,
                        work.instruction(), null, null, turns, pin.guidance(), "", "", List.of(), pin.timeoutSeconds());
                var events = new Attempt.Events(input);
                try {
                    long pid = transport.send(input, events);
                    var last = events.terminal();
                    if ("result".equals(last.path("type").asText()))
                        return new Result("succeeded", last.get("output").textValue(), pid, events.usage(), null);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                } catch (IOException failed) {
                    return Result.failure();
                }
                return Result.failure();
            }
        }));
    }

    // Explicit file mode keeps the original API-only contract: no browser console or demo routes.
    static void serve(Path data, int port) throws IOException, InterruptedException {
        Files.createDirectories(data);
        try (var channel = FileChannel.open(data.resolve("case.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var lock = channel.tryLock(); var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            if (lock == null) throw new IOException("Data directory is already in use");
            var access = open(data);
            var server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
            String host = "127.0.0.1:" + server.getAddress().getPort();
            server.setExecutor(executor);
            server.createContext("/", exchange -> {
                try (exchange) {
                    var headers = exchange.getRequestHeaders();
                    exchange.getResponseHeaders().set("Cache-Control", "no-store");
                    exchange.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
                    String path = exchange.getRequestURI().getPath();
                    var sites = headers.get("Sec-Fetch-Site");
                    if (!List.of(host).equals(headers.get("Host"))
                            || headers.containsKey("Origin") && !List.of("http://" + host).equals(headers.get("Origin"))
                            || sites != null && (sites.size() != 1 || "cross-site".equalsIgnoreCase(sites.getFirst()))) {
                        Main.problem(exchange, 403, "禁止访问");
                    } else if (path.equals("/runs") || path.startsWith("/runs/")) {
                        access.handle(exchange, path);
                    } else Main.problem(exchange, 404, "未找到接口");
                }
            });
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

    public static void main(String[] args) throws Exception {
        var req = JSON.readValue(System.in, Attempt.class);
        String text = req.role() + " / " + req.history().size() + "\n" + req.instruction();
        System.out.write(req.event("result", "output", text));
        System.out.write('\n');
        System.out.flush();
    }
}
