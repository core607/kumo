package kumo;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.nio.file.Path;
import java.util.*;

/** Images contain the harness and its adapter. Users cannot supply a command, script or pod spec. */
final class EngineCatalog {
    static final String DEFAULT = "builtin";
    record Engine(String id, String name, String image, boolean enabled, int version, boolean builtin, boolean deleted) {
        String placementProblem(boolean job) {
            if (!builtin && !job) return "自定义执行引擎需要 Kubernetes 环境";
            if (job && image.isBlank()) return "该引擎未配置 Worker 镜像";
            return "";
        }
    }
    record Config(List<Engine> versions) {}
    private Config state;
    private final Path path;

    EngineCatalog(Path data, String image) throws IOException {
        path = data.resolve("engines.json");
        boolean initializing = !MysqlCatalog.exists(path);
        if (initializing) {
            state = new Config(List.of(new Engine(DEFAULT, "内置 Worker", image == null ? "" : image,
                    true, 1, true, false)));
            MysqlCatalog.seed(path, state, tx -> {});
        }
        reload();
        var prior = resolve(DEFAULT);
        // A competing replica may have won first publication with a different image.
        if (!initializing && image != null && !image.isBlank() && !image.equals(prior.image())) {
            var versions = new ArrayList<>(state.versions());
            versions.add(new Engine(DEFAULT, prior.name(), image, true, prior.version()+1, true, false));
            var updated = new Config(List.copyOf(versions));
            Registry.save(path, updated);
            state = updated;
        }
        MysqlCatalog.onRefresh(data, this::reload);
    }

    private synchronized void reload() throws IOException { state = MysqlCatalog.read(path, Config.class); }

    synchronized List<Engine> list() {
        var items = new LinkedHashMap<String,Engine>();
        for (var row : state.versions) items.put(row.id, row);
        return items.values().stream().filter(e -> !e.deleted).toList();
    }

    synchronized Engine resolve(String id) {
        return list().stream().filter(e -> e.id.equals(id) && e.enabled).findFirst()
                .orElseThrow(() -> new Registry.Conflict("执行引擎未启用或已移除"));
    }

    synchronized Engine pinned(String id, int version) {
        if (id == null && version == 0) return resolve(DEFAULT);
        return state.versions.stream().filter(e -> e.id.equals(id) && e.version == version && e.enabled && !e.deleted)
                .findFirst().orElseThrow(() -> new Registry.Conflict("任务所用执行引擎版本缺失"));
    }

    static String image(String input) {
        if (input == null || input.length() > 512 || !input.matches(
                "(?:[a-z0-9][a-z0-9.-]*(?::[0-9]{1,5})?/)?(?:[a-z0-9]+(?:[._-]+[a-z0-9]+)*/)*"
                + "[a-z0-9]+(?:[._-]+[a-z0-9]+)*(?::[a-zA-Z0-9_][a-zA-Z0-9_.-]{0,127}|@sha256:[a-f0-9]{64})"))
            throw new IllegalArgumentException("镜像需要明确的标签或摘要");
        return input;
    }

    synchronized Engine publish(JsonNode body, boolean delete, boolean used) throws IOException {
        String id = body.path("id").textValue();
        if (id == null || !body.path("version").isInt() || body.size() != (delete ? 2 : 5))
            throw new IllegalArgumentException();
        var previous = list().stream().filter(row -> row.id.equals(id)).findFirst().orElse(null);
        int version = body.get("version").intValue();
        if (id.isEmpty() ? version != 0 || delete : previous == null || previous.version != version)
            throw new Registry.Conflict("执行引擎版本已变更，请刷新");
        if (previous != null && previous.builtin) throw new Registry.Conflict("内置执行引擎由部署提供");
        String name = delete ? previous.name : body.path("name").textValue();
        if (name == null || name.isBlank() || name.length() > 60 || name.chars().anyMatch(Character::isISOControl)
                || !delete && !body.path("enabled").isBoolean()) throw new IllegalArgumentException();
        if (delete && used) throw new Registry.Conflict("仍有 Agent 或未结束的任务引用该执行引擎");
        if (!delete && list().stream().anyMatch(e -> !e.id.equals(id) && e.name.equalsIgnoreCase(name.strip())))
            throw new Registry.Conflict("执行引擎名称已存在");
        var item = new Engine(id.isEmpty() ? UUID.randomUUID().toString() : id, name.strip(),
                delete ? previous.image : image(body.path("image").textValue()),
                !delete && body.path("enabled").booleanValue(), version + 1, false, delete);
        var history = new ArrayList<>(state.versions);
        history.add(item);
        var next = new Config(List.copyOf(history));
        Registry.save(path, next);
        state = next;
        return item;
    }
}
