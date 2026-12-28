package kumo;

import com.fasterxml.jackson.databind.DeserializationFeature;
import java.io.IOException;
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
        return new Access(new RunBook(data, () -> config == null
                ? new Settings(List.of(), List.of()) : load(Path.of(config)), new Runner() {
            public String provider() { return provider; }
            public Result run(Work work) {
                var pin = work.pin();
                var turns = work.history().stream().map(t -> new Attempt.Turn(t.instruction(), t.output())).toList();
                var input = new Attempt(1, work.runId(), work.attemptId(), pin.agentId(), "invoke", 0,
                        work.instruction(), null, null, turns, pin.guidance(), pin.timeoutSeconds());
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

    public static void main(String[] args) throws Exception {
        var req = JSON.readValue(System.in, Attempt.class);
        String text = req.role() + " / " + req.history().size() + "\n" + req.instruction();
        System.out.write(req.event("result", "output", text));
        System.out.write('\n');
        System.out.flush();
    }
}
