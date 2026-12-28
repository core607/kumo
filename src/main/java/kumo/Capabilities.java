package kumo;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

/** Deployment files and published Markdown share the same version and hash checks. */
final class Capabilities {
    record Skill(String id, String version, String sha256) {}
    record View(List<String> models, List<Skill> skills, List<String> mcpTools) {}
    static final String TOOL = "kumo.read_policy";
    private static final String MODEL = "[A-Za-z0-9][A-Za-z0-9_.:/-]{0,127}";
    private final Map<Skill, String> deployment = new LinkedHashMap<>();
    private Map<Skill, String> documents;
    volatile View view;

    Capabilities(String model, Map<String,String> config) throws IOException {
        var models = new LinkedHashSet<String>();
        if (!model.isEmpty()) models.add(model);
        String extra = config.getOrDefault("KUMO_MODEL_IDS", "");
        String tools = config.getOrDefault("KUMO_MCP_TOOLS", "");
        if (!extra.isEmpty()) models.addAll(List.of(extra.split(",", -1)));
        if (models.size() > 32 || models.stream().anyMatch(id -> !id.matches(MODEL))
                || !(tools.isEmpty() || tools.equals(TOOL))) {
            throw new IllegalArgumentException("Invalid model or MCP allowlist");
        }
        String directory = config.getOrDefault("KUMO_SKILL_DIR", "");
        if (!directory.isEmpty()) load(Path.of(directory));
        documents = deployment;
        view = new View(List.copyOf(models), List.copyOf(documents.keySet()), tools.isEmpty() ? List.of() : List.of(TOOL));
    }

    private void load(Path root) throws IOException {
        if (!Files.isDirectory(root, NOFOLLOW_LINKS)) throw new IOException("Invalid approved skill directory");
        try (var entries = Files.list(root)) {
            var files = entries.limit(129).sorted().toList();
            if (files.size() > 128) throw new IOException("Too many approved skills");
            for (Path file : files) {
                String name = file.getFileName().toString();
                if (!name.matches("[a-z][a-z0-9_-]{0,39}@[A-Za-z0-9][A-Za-z0-9._-]{0,39}[.]md")
                        || !Files.isRegularFile(file, NOFOLLOW_LINKS)) throw new IOException("Invalid approved skill");
                try (var in = Files.newInputStream(file, NOFOLLOW_LINKS)) {
                    var bytes = in.readNBytes(8193);
                    String text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
                    if (bytes.length > 8192 || text.isBlank() || text.indexOf(0) >= 0)
                        throw new IOException("Invalid approved skill text");
                    String[] ref = name.substring(0, name.length() - 3).split("@");
                    deployment.put(skill(ref[0], ref[1], text), text);
                }
            }
        }
    }

    static Skill skill(String id, String version, String text) {
        if (!id.matches("[a-z][a-z0-9_-]{0,39}") || !version.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,39}")
                || text.isBlank() || text.indexOf(0) >= 0 || !StandardCharsets.UTF_8.newEncoder().canEncode(text))
            throw new IllegalArgumentException();
        var bytes = text.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > 8192) throw new IllegalArgumentException();
        try {
            var digest = MessageDigest.getInstance("SHA-256").digest(bytes);
            return new Skill(id, version, HexFormat.of().formatHex(digest));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    Map<Skill, String> deployment() { return Collections.unmodifiableMap(deployment); }

    synchronized void installSkills(Map<Skill, String> enabled) {
        documents = Map.copyOf(enabled);
        view = new View(view.models(), List.copyOf(enabled.keySet()), view.mcpTools());
    }

    static String render(Skill skill, String text) {
        return "\n\n[Skill " + skill.id() + "@" + skill.version() + "]\n" + text;
    }

    synchronized List<Skill> resolve(List<Skill> requested) {
        if (requested.size() > 4) throw new Registry.Conflict("每个 Agent 最多选择四个 Skill");
        var ids = new HashSet<String>();
        var selected = new ArrayList<Skill>();
        for (var ref : requested) {
            if (!ids.add(ref.id())) throw new Registry.Conflict("同一个 Skill 只能选择一个版本");
            selected.add(view.skills().stream().filter(s -> s.id().equals(ref.id()) && s.version().equals(ref.version())
                    && (ref.sha256() == null || ref.sha256().equals(s.sha256()))).findFirst()
                    .orElseThrow(() -> new Registry.Conflict("找不到已审核的 Skill 版本或内容已变更")));
        }
        return List.copyOf(selected);
    }

    synchronized String validate(String model, List<Skill> skills, List<String> tools) {
        if (!model.isEmpty() && !view.models().contains(model)) throw new Registry.Conflict("当前部署不允许该模型");
        if (tools.size() > 8 || new HashSet<>(tools).size() != tools.size()
                || !view.mcpTools().containsAll(tools)) throw new Registry.Conflict("当前部署不允许该 MCP 工具");
        var text = new StringBuilder();
        for (var skill : skills) {
            var content = documents.get(skill);
            if (content == null) throw new Registry.Conflict("Skill 缺失或内容已变更，请核对后重新发布");
            text.append(render(skill, content));
        }
        return text.toString();
    }
}
