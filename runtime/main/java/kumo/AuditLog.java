package kumo;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.*;
import java.time.DateTimeException;
import java.time.Instant;
import java.util.*;

/** Immutable, ordered audit entries. Each search pins its own upper bound. */
final class AuditLog {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int SIZE = 20;
    private static final Set<String> FILTERS = Set.of("actor", "module", "action", "from", "to", "page", "snapshot");
    private final Path directory;
    private final MysqlState database;
    private volatile long sequence;

    AuditLog(Path data) throws IOException {
        this(data, null);
    }

    AuditLog(Path data, MysqlState database) throws IOException {
        this.database = database;
        if (database != null) {
            directory = null;
            return;
        }
        directory = Files.createDirectories(data.resolve("audit"));
        try (var paths = Files.list(directory)) {
            sequence = paths.map(path -> path.getFileName().toString()).filter(name -> name.matches("[1-9][0-9]*\\.json"))
                    .mapToLong(name -> Long.parseLong(name.substring(0, name.indexOf('.')))).max().orElse(0);
        }
    }

    private record Event(String time, String actor, String module, String action, String target, int status,
                         Map<String, String> before, Map<String, String> after) {
        Event {
            actor = identifier(actor);
            target = identifier(target);
            before = safe(before);
            after = safe(after);
        }
    }

    private static String identifier(String value) {
        return value != null && value.matches("[\\p{IsHan}A-Za-z0-9_.@:/-]{1,128}") ? value : "—";
    }

    private static Map<String, String> safe(Map<String, String> source) {
        var result = new TreeMap<String, String>();
        if (source != null) source.forEach((field, value) -> {
            if (field == null || value == null) return;
            boolean keep = switch (field) {
                case "hasKey", "enabled", "passwordChanged", "credentialChanged", "promptChanged" -> value.matches("true|false");
                case "environment", "role", "engine", "thinking" -> value.matches("[A-Za-z0-9_.-]{1,64}");
                case "defaultModel", "model" -> value.matches("[A-Za-z0-9_.:/-]{0,128}");
                case "capacity", "cpuMillis", "memoryMiB", "contextLength", "maxOutputTokens",
                     "version", "timeoutSeconds", "concurrency", "skills", "mcpTools", "agents", "applications",
                     "bindings", "grants", "permissions", "users", "roles", "disabledSkills", "disabledTools",
                     "disabledModels" -> value.matches("[0-9]{1,10}");
                default -> field.matches("allocation:(?:[A-Za-z][A-Za-z0-9_-]{0,39}"
                        + "|[\\p{L}\\p{N}_. -]{1,60} \\([A-Za-z][A-Za-z0-9_-]{0,39}\\))")
                        && value.matches("[0-9]{1,3}");
            };
            if (keep) result.put(field, value);
        });
        return result;
    }

    synchronized void append(String actor, String module, String action, String target, int status,
                             Map<String, String> before, Map<String, String> after) throws IOException {
        var event = new Event(Instant.now().toString(), actor, module, action, target, status, before, after);
        if (database != null) {
            var bytes = JSON.writeValueAsBytes(event);
            database.transaction(tx -> {
                long prior = tx.read("audit.head").version();
                tx.write("audit." + (prior + 1), 0, bytes);
                return tx.write("audit.head", prior, new byte[0]);
            });
            return;
        }
        var destination = directory.resolve((sequence + 1) + ".json");
        if (Files.exists(destination, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Audit sequence conflict");
        var tmp = Files.createTempFile(directory, ".audit-", ".tmp");
        try {
            Files.write(tmp, JSON.writeValueAsBytes(event), StandardOpenOption.WRITE, StandardOpenOption.SYNC);
            Files.move(tmp, destination, StandardCopyOption.ATOMIC_MOVE);
            sequence++;
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    private static String text(JsonNode body, String field) {
        if (!body.has(field)) return "";
        var value = body.get(field).textValue();
        if (value == null || value.length() > 128) throw new IllegalArgumentException();
        return value.strip();
    }

    private static Instant instant(String text, Instant fallback) {
        try { return text.isEmpty() ? fallback : Instant.parse(text); }
        catch (DateTimeException bad) { throw new IllegalArgumentException(); }
    }

    Object page(JsonNode filters) throws IOException {
        if (filters == null || !filters.isObject() || !FILTERS.containsAll(filters.propertyStream()
                .map(Map.Entry::getKey).toList())) throw new IllegalArgumentException();
        String actor = text(filters, "actor").toLowerCase(Locale.ROOT);
        String module = text(filters, "module"), action = text(filters, "action");
        Instant from = instant(text(filters, "from"), Instant.MIN), to = instant(text(filters, "to"), Instant.MAX);
        var page = filters.path("page");
        var snapshot = filters.path("snapshot");
        int number = page.isMissingNode() ? 1 : page.isInt() ? page.intValue() : 0;
        long head = database == null ? sequence : database.read("audit.head").version();
        long end = snapshot.isMissingNode() ? head :
                snapshot.isIntegralNumber() && snapshot.canConvertToLong() ? snapshot.longValue() : -1;
        if (number < 1 || end < 0 || end > head || !from.isBefore(to)) throw new IllegalArgumentException();

        // A newly appended event must not shift the next page of a search already in progress.
        var items = new ArrayList<Event>();
        var modules = new TreeSet<String>();
        var actions = new TreeSet<String>();
        long offset = (number - 1L) * SIZE, total = 0;
        Map<String,MysqlState.Value> block = Map.of();
        for (long id = end; id > 0; id--) {
            Event event;
            if (database == null) event = JSON.readValue(directory.resolve(id + ".json").toFile(), Event.class);
            else {
                if (!block.containsKey("audit." + id)) {
                    var keys = new ArrayList<String>();
                    for (long cursor = id; cursor > Math.max(0, id - 256); cursor--) keys.add("audit." + cursor);
                    block = database.snapshot(keys);
                }
                var bytes = block.get("audit." + id).bytes();
                if (bytes == null) throw new IOException("Missing audit event");
                event = JSON.readValue(bytes, Event.class);
            }
            modules.add(event.module);
            actions.add(event.action);
            if (!event.actor.toLowerCase(Locale.ROOT).contains(actor)
                    || !module.isEmpty() && !module.equals(event.module)
                    || !action.isEmpty() && !action.equals(event.action)) continue;
            Instant time = Instant.parse(event.time);
            if (time.isBefore(from) || !time.isBefore(to)) continue;
            if (total++ >= offset && items.size() < SIZE) items.add(event);
        }
        return Map.of("page", number, "pageSize", SIZE, "snapshot", end, "total", total, "items", items,
                "modules", modules, "actions", actions);
    }
}
