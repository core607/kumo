package kumo;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.nio.file.Path;
import java.util.*;
import kumo.Capabilities.Skill;

import static java.nio.charset.StandardCharsets.UTF_8;

/** Only console publications and enablement choices are persisted. Deployment files remain read-only. */
final class SkillCatalog {
    record Item(String id, String version, String sha256, boolean enabled, String source, int bytes) {}
    record View(int revision, List<Item> items) {}
    private record Document(Skill skill, String text, boolean deleted) {}
    private record State(int revision, List<Document> documents, Set<String> disabled) {}
    private final Path file;
    private final Capabilities capabilities;
    private State state;
    private Map<Skill, String> available;

    SkillCatalog(Path data, Capabilities capabilities) throws IOException {
        this(data, capabilities, legacy(data));
    }

    private static List<String> legacy(Path data) throws IOException {
        Path policy = data.resolve("policy.json");
        if (MysqlCatalog.exists(data.resolve("skills.json")) || !MysqlCatalog.exists(policy)) return List.of();
        return ResourcePolicy.parse(MysqlCatalog.read(policy, JsonNode.class)).disabledSkills();
    }

    SkillCatalog(Path data, Capabilities capabilities, List<String> legacyDisabled) throws IOException {
        this.capabilities = capabilities;
        file = data.resolve("skills.json");
        if (!MysqlCatalog.exists(file)) {
            state = new State(0, List.of(), Set.copyOf(legacyDisabled));
            MysqlCatalog.seed(file, state, tx -> {});
        }
        reload();
        MysqlCatalog.onRefresh(data, this::reload);
    }

    private synchronized void reload() throws IOException {
        state = MysqlCatalog.read(file, State.class);
        available = new LinkedHashMap<>(capabilities.deployment());
        var used = new HashSet<String>();
        for (Skill skill : available.keySet()) used.add(key(skill));
        for (Document doc : state.documents()) {
            Skill ref = doc.skill();
            if (!used.add(key(ref)) || !ref.equals(Capabilities.skill(ref.id(), ref.version(), doc.text())))
                throw new IOException("Skill version conflicts with deployment or stored content");
            if (!doc.deleted()) available.put(ref, doc.text());
        }
        install();
    }

    private static String key(Skill ref) { return ref.id() + "@" + ref.version(); }

    private void install() {
        var enabled = new LinkedHashMap<>(available);
        enabled.keySet().removeIf(skill -> state.disabled().contains(key(skill)));
        capabilities.installSkills(enabled);
    }

    synchronized View view() {
        return new View(state.revision(), available.entrySet().stream().map(entry -> {
            var ref = entry.getKey();
            return new Item(ref.id(), ref.version(), ref.sha256(), !state.disabled().contains(key(ref)),
                    capabilities.deployment().containsKey(ref) ? "deployment" : "console",
                    entry.getValue().getBytes(UTF_8).length);
        }).toList());
    }

    private static String text(JsonNode body, String field) {
        if (body == null || !body.isObject() || !body.path(field).isTextual()) throw new IllegalArgumentException();
        return body.get(field).textValue();
    }

    private static Document draft(JsonNode body) {
        String content = text(body, "text");
        return new Document(Capabilities.skill(text(body, "id"), text(body, "version"), content), content, false);
    }

    Map<String, Object> test(JsonNode body) {
        var doc = draft(body);
        if (body.size() != 3) throw new IllegalArgumentException();
        return Map.of("sha256", doc.skill().sha256(), "bytes", doc.text().getBytes(UTF_8).length,
                "text", Capabilities.render(doc.skill(), doc.text()));
    }

    private Skill existing(JsonNode body) {
        var ref = new Skill(text(body, "id"), text(body, "version"), text(body, "sha256"));
        if (!available.containsKey(ref)) throw new Registry.Conflict("Skill 已移除或内容已变更，请刷新后重试");
        return ref;
    }

    synchronized Map<String, String> read(JsonNode body) {
        var ref = existing(body);
        if (body.size() != 3) throw new IllegalArgumentException();
        return Map.of("text", available.get(ref));
    }

    synchronized View publish(JsonNode body, Set<String> references) throws IOException {
        String action = text(body, "action");
        if (body.size() != 5 || !body.path("revision").isInt()) throw new IllegalArgumentException();
        if (state.revision() != body.get("revision").intValue())
            throw new Registry.Conflict("Skill 列表已更新，请刷新后重试");
        var documents = new ArrayList<>(state.documents());
        var disabled = new LinkedHashSet<>(state.disabled());
        var next = new LinkedHashMap<>(available);
        if (action.equals("create") || action.equals("edit")) {
            var doc = draft(body);
            var ref = doc.skill();
            boolean exists = available.keySet().stream().anyMatch(s -> s.id().equals(ref.id()));
            if (action.equals("create") == exists)
                throw new Registry.Conflict(exists ? "该 Skill 已存在，请通过编辑创建新版本" : "找不到待编辑的 Skill");
            if (available.keySet().stream().anyMatch(s -> key(s).equals(key(ref)))
                    || documents.stream().anyMatch(d -> key(d.skill()).equals(key(ref))))
                throw new Registry.Conflict("该版本号已使用，请填写新版本号");
            documents.add(doc);
            next.put(ref, doc.text());
        } else {
            var ref = existing(body);
            switch (action) {
                case "enable" -> disabled.remove(key(ref));
                case "disable" -> disabled.add(key(ref));
                case "delete" -> {
                    if (capabilities.deployment().containsKey(ref)) throw new Registry.Conflict("部署目录中的版本只能停用");
                    if (references.contains(key(ref))) throw new Registry.Conflict("该版本仍被引用，请先解除绑定");
                    documents.replaceAll(d -> ref.equals(d.skill()) ? new Document(ref, d.text(), true) : d);
                    disabled.remove(key(ref));
                    next.remove(ref);
                }
                default -> throw new IllegalArgumentException();
            }
        }
        var updated = new State(state.revision() + 1, documents, disabled);
        Registry.save(file, updated);
        state = updated;
        available = next;
        install();
        return view();
    }
}
