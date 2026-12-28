package kumo;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.*;

/** Published references are stable service IDs, independent of the upstream model ID. */
final class ModelServices {
    record Model(String id, int version, String name, String url, String modelId, String thinking,
                 int contextLength, int maxOutputTokens, boolean supportsToolCall, boolean enabled, boolean hasKey) {}
    record View(List<Model> items, String defaultModel) {}

    private record Revision(Model model, String sealed, boolean deleted) {}
    private record Catalog(List<Revision> history, String defaultModel, int policyVersion) {}
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String MODEL = "[A-Za-z0-9][A-Za-z0-9_.:/-]{0,127}";
    private static final Set<String> THINKING = Set.of("auto", "off", "low", "high", "max");

    private final Path file;
    private final CredentialStore store;
    private final boolean mock;
    private Catalog catalog;

    ModelServices(Path data, Map<String, String> env) throws IOException {
        file = data.resolve("models.json");
        store = new CredentialStore(data, env);
        mock = "1".equals(env.get("KUMO_MOCK"));
        MysqlCatalog.onRefresh(data, this::reload);
        if (MysqlCatalog.exists(file)) {
            reload();
            return;
        }
        String primary = env.getOrDefault("KUMO_MODEL_ID", "");
        String url = env.getOrDefault("KUMO_MODEL_URL", "");
        String key = mock && !url.isEmpty() ? "kumo-mock" : env.getOrDefault("KUMO_MODEL_KEY", "");
        var ids = new LinkedHashSet<String>();
        if (!primary.isEmpty()) ids.add(primary);
        String more = env.getOrDefault("KUMO_MODEL_IDS", "");
        if (!more.isEmpty()) ids.addAll(List.of(more.split(",", -1)));
        if (ids.size() > 32 || url.isEmpty() != key.isEmpty()) throw new IllegalArgumentException();
        var versions = new ArrayList<Revision>();
        for (String id : ids) {
            if (!id.matches(MODEL)) throw new IllegalArgumentException();
            if (!url.isEmpty()) checkUrl(url);
            var model = new Model(id, 1, id, url, id, "auto", 0, 0, true, true, !key.isEmpty());
            versions.add(revision(model, key));
        }
        catalog = new Catalog(versions, primary, 0);
        if (!versions.isEmpty() || MysqlCatalog.credentials(data) != null) {
            MysqlCatalog.seed(file, catalog, tx -> {});
            reload();
        }
    }

    private synchronized void reload() throws IOException {
        var next = MysqlCatalog.read(file, Catalog.class);
        for (Revision revision : next.history()) if (!revision.sealed().isEmpty()) secret(revision);
        catalog = next;
    }

    private static String purpose(Model model) throws IOException {
        return "model:v1:" + JSON.writeValueAsString(model);
    }

    private Revision revision(Model model, String key) throws IOException {
        if (!key.isEmpty() && !key.matches("[!-~]{1,4096}")) throw new IllegalArgumentException();
        return new Revision(model, key.isEmpty() ? "" : store.seal(purpose(model), key), false);
    }

    private String secret(Revision revision) throws IOException {
        if (revision.sealed().isEmpty()) throw new Registry.Conflict("模型凭证不可用，请重新配置");
        return store.open(purpose(revision.model()), revision.sealed());
    }

    private Map<String, Revision> latest() {
        var versions = new LinkedHashMap<String, Revision>();
        for (Revision entry : catalog.history()) versions.put(entry.model().id(), entry);
        versions.values().removeIf(Revision::deleted);
        return versions;
    }

    synchronized View view() { return view(null); }

    // A later write through the legacy policy API wins until the operator next updates the model catalog.
    private String primary(ResourcePolicy policy) {
        if (policy != null && policy.version() > catalog.policyVersion() && !policy.defaultModel().isEmpty()) {
            var candidate = latest().get(policy.defaultModel());
            if (candidate != null && candidate.model().enabled()) return policy.defaultModel();
        }
        return catalog.defaultModel();
    }

    synchronized View view(ResourcePolicy policy) {
        return new View(latest().values().stream().map(Revision::model).toList(), primary(policy));
    }

    synchronized Model resolve(String id) {
        var revision = latest().get(id.isEmpty() ? catalog.defaultModel() : id);
        if (revision == null || !revision.model().enabled())
            throw new Registry.Conflict("模型不存在或已停用，请核对模型配置");
        return revision.model();
    }

    private void checkUrl(String url) {
        try {
            var uri = new URI(url);
            boolean endpoint = mock ? "http".equals(uri.getScheme()) && "127.0.0.1".equals(uri.getHost()) && uri.getPort() > 0
                    : "https".equals(uri.getScheme());
            if (endpoint && uri.getHost() != null && uri.getPort() != 0 && uri.getPort() <= 65535
                    && uri.getUserInfo() == null && uri.getQuery() == null && uri.getFragment() == null
                    && !url.contains("$") && !url.contains("\\")) return;
        } catch (URISyntaxException ignored) { /* Never include a malformed URL in errors. */ }
        throw new IllegalArgumentException();
    }

    private static String text(JsonNode body, String key, int max) {
        String value = body.path(key).textValue();
        if (value == null || value.length() > max || value.chars().anyMatch(Character::isISOControl)
                || !StandardCharsets.UTF_8.newEncoder().canEncode(value)) throw new IllegalArgumentException();
        return value;
    }

    private static int number(JsonNode body, String key, int max) {
        var value = body.path(key);
        if (!value.isInt() || value.intValue() < 0 || value.intValue() > max) throw new IllegalArgumentException();
        return value.intValue();
    }

    private Revision expected(JsonNode body) {
        String id = text(body, "id", 128);
        int version = number(body, "version", Integer.MAX_VALUE - 1);
        if (id.isEmpty() && version == 0) return null;
        var current = latest().get(id);
        if (current == null || current.model().version() != version)
            throw new Registry.Conflict("模型版本已变化，请刷新后重试");
        return current;
    }

    private Revision draft(JsonNode body, Revision previous) throws IOException {
        if (body.size() != 12 || !"save".equals(text(body, "action", 16))
                || !body.path("enabled").isBoolean() || !body.path("supportsToolCall").isBoolean())
            throw new IllegalArgumentException();
        String name = text(body, "name", 60).strip(), modelId = text(body, "modelId", 128);
        String url = text(body, "url", 2048), key = text(body, "apiKey", 4096);
        String thinking = text(body, "thinking", 16);
        if (name.isBlank() || !modelId.matches(MODEL) || !THINKING.contains(thinking))
            throw new IllegalArgumentException();
        checkUrl(url);
        if (key.isEmpty()) {
            if (previous == null || !previous.model().url().equals(url))
                throw new Registry.Conflict("新增模型或修改服务地址时请填写 API Key");
            key = secret(previous);
        }
        var model = new Model(previous == null ? "m-" + UUID.randomUUID() : previous.model().id(),
                previous == null ? 1 : previous.model().version() + 1, name, url, modelId, thinking,
                number(body, "contextLength", 2_000_000), number(body, "maxOutputTokens", 262_144),
                body.get("supportsToolCall").booleanValue(), body.get("enabled").booleanValue(), true);
        return revision(model, key);
    }

    View publish(JsonNode body, Set<String> references) throws IOException {
        return publish(body, references, null);
    }

    synchronized View publish(JsonNode body, Set<String> references, ResourcePolicy policy) throws IOException {
        String action = text(body, "action", 16);
        var current = expected(body);
        String primary = primary(policy);
        Revision next;
        boolean revoke;
        if (action.equals("save")) {
            if (current == null && latest().size() >= 32) throw new Registry.Conflict("最多配置 32 个模型服务");
            next = draft(body, current);
            revoke = current != null && !body.get("apiKey").textValue().isEmpty();
        } else {
            if (body.size() != 3 || current == null) throw new IllegalArgumentException();
            Model model = current.model();
            boolean enabled = model.enabled();
            revoke = action.equals("delete");
            switch (action) {
                case "activateDefault" -> {
                    if (!primary.isEmpty()) throw new Registry.Conflict("默认模型已变化，请刷新列表后确认");
                    primary = model.id();
                    enabled = true;
                }
                case "pauseDefault" -> {
                    if (!primary.equals(model.id()) || !enabled)
                        throw new Registry.Conflict("默认模型已变化，请刷新列表后确认");
                    enabled = false;
                }
                case "enable" -> enabled = true;
                case "disable" -> enabled = false;
                case "default" -> {
                    if (!enabled) throw new Registry.Conflict("请先启用模型");
                    primary = model.id();
                }
                case "delete" -> {
                    if (references.contains(model.id())) throw new Registry.Conflict("该模型仍有引用，请先解除绑定");
                    enabled = false;
                }
                default -> throw new IllegalArgumentException();
            }
            var changed = new Model(model.id(), model.version() + 1, model.name(), model.url(), model.modelId(),
                    model.thinking(), model.contextLength(), model.maxOutputTokens(), model.supportsToolCall(),
                    enabled, !revoke && model.hasKey());
            next = revoke ? new Revision(changed, "", true) : revision(changed, model.hasKey() ? secret(current) : "");
        }
        String id = next.model().id();
        if (primary.isEmpty() && next.model().enabled())
            throw new Registry.Conflict("请先保存为停用状态，再确认启用并设为默认");
        if (action.equals("save") && current != null && current.model().enabled() != next.model().enabled())
            throw new Registry.Conflict("请通过启用或停用操作变更模型状态");
        if (primary.equals(id) && (action.equals("delete") || action.equals("disable")))
            throw new Registry.Conflict("请先切换默认模型，或单独确认暂停默认模型");
        var history = new ArrayList<>(catalog.history());
        // Disable affects new admissions. Credential replacement and deletion also fence queued attempts.
        if (revoke) history.replaceAll(old -> old.model().id().equals(id) ? new Revision(old.model(), "", false) : old);
        history.add(next);
        var updated = new Catalog(history, primary, policy == null ? catalog.policyVersion() : policy.version());
        Registry.save(file, updated);
        catalog = updated;
        return view();
    }

    synchronized Map<String, String> preview(JsonNode body) throws IOException {
        if (body.size() == 2) {
            var stored = expected(body);
            if (stored == null) throw new IllegalArgumentException();
            return environment(stored);
        }
        return environment(draft(body, expected(body)));
    }

    synchronized boolean granted(String id, int version) {
        return catalog.history().stream().anyMatch(r -> r.model().id().equals(id) && r.model().version() == version
                && r.model().enabled() && !r.sealed().isEmpty() && !r.deleted());
    }

    synchronized Map<String, String> environment(String id, int version) throws IOException {
        for (Revision revision : catalog.history().reversed()) {
            Model model = revision.model();
            if (model.id().equals(id) && model.version() == version && model.enabled()) return environment(revision);
        }
        throw new Registry.Conflict("指定的模型版本不可用");
    }

    private Map<String, String> environment(Revision revision) throws IOException {
        Model model = revision.model();
        checkUrl(model.url());
        return Map.of("KUMO_MODEL_REF", model.id(), "KUMO_MODEL_ID", model.modelId(),
                "KUMO_MODEL_URL", model.url(), "KUMO_MODEL_KEY", secret(revision),
                "KUMO_MODEL_THINKING", model.thinking(), "KUMO_MODEL_CONTEXT", Integer.toString(model.contextLength()),
                "KUMO_MODEL_OUTPUT", Integer.toString(model.maxOutputTokens()),
                "KUMO_MODEL_TOOLS", Boolean.toString(model.supportsToolCall()));
    }
}
