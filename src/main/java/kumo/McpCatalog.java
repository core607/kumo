package kumo;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.Path;
import java.util.*;

/** Agent bindings name tools within one service. Only a worker receives the credential. */
final class McpCatalog {
    record Tool(String name, String description, JsonNode inputSchema) {}
    record Service(String id, int version, String name, String url, boolean enabled, boolean hasToken,
                   List<Tool> tools, List<String> allowed) {
        Tool tool(String name) {
            return tools.stream().filter(t -> t.name().equals(name)).findFirst().orElse(null);
        }
    }
    record View(List<Service> items) {}
    private record Entry(Service service, String sealed, boolean credentialChanged, boolean deleted) {}

    private static final ObjectMapper JSON = new ObjectMapper();
    private final Path file;
    private final CredentialStore store;
    private final boolean mock;
    private List<Entry> history;

    McpCatalog(Path data, Map<String, String> env) throws IOException {
        file = data.resolve("mcp.json");
        mock = "1".equals(env.get("KUMO_MOCK"));
        store = new CredentialStore(data, env);
        reload();
        MysqlCatalog.onRefresh(data, this::reload);
    }

    private synchronized void reload() throws IOException {
        history = MysqlCatalog.exists(file) ? List.of(MysqlCatalog.read(file, Entry[].class)) : List.of();
        for (Entry entry : current().values()) token(entry);
    }

    private static String purpose(Service service) throws IOException {
        return "mcp:v1:" + JSON.writeValueAsString(service);
    }

    private String token(Entry entry) throws IOException {
        return entry.service.hasToken ? store.open(purpose(entry.service), entry.sealed) : "";
    }

    private Map<String, Entry> current() {
        var entries = new LinkedHashMap<String, Entry>();
        for (var item : history) entries.put(item.service.id, item);
        entries.values().removeIf(Entry::deleted);
        return entries;
    }

    synchronized View view() { return new View(current().values().stream().map(Entry::service).toList()); }

    synchronized List<String> tools() {
        return view().items.stream().filter(Service::enabled)
                .flatMap(s -> s.allowed.stream().map(name -> s.id + "." + name)).toList();
    }

    private static String text(JsonNode body, String key, int limit) {
        String value = body.path(key).textValue();
        if (value == null || value.length() > limit || value.chars().anyMatch(Character::isISOControl))
            throw new IllegalArgumentException();
        return value;
    }

    private synchronized Entry expected(JsonNode body) {
        String id = text(body, "id", 32);
        if (!body.path("version").isInt()) throw new IllegalArgumentException();
        int version = body.get("version").intValue();
        if (id.isEmpty() && version == 0) return null;
        Entry old = current().get(id);
        if (old == null || version != old.service.version) throw new Registry.Conflict("MCP 服务已变化，请刷新后重试");
        return old;
    }

    private String credential(JsonNode body, Entry old) throws IOException {
        String supplied = text(body, "token", 4096);
        if (!supplied.isEmpty() && !supplied.matches("[A-Za-z0-9._~+/-]+=*")) throw new IllegalArgumentException();
        if (!supplied.isEmpty() || old == null || !old.service.hasToken) return supplied;
        if (!old.service.url.equals(text(body, "url", 2048)))
            throw new Registry.Conflict("更换服务地址时请重新填写令牌");
        return token(old);
    }

    Map<String, Object> test(JsonNode body) throws IOException {
        Entry old = expected(body);
        return Map.of("tools", new McpDiscovery(text(body, "url", 2048), credential(body, old), mock).discover());
    }

    View publish(JsonNode body, Set<String> referencedTools) throws IOException {
        String action = text(body, "action", 16);
        Entry old = expected(body);
        Service next;
        boolean replaced = false, deleted = false;
        String secret;
        if (action.equals("save")) {
            String name = text(body, "name", 60).strip(), url = text(body, "url", 2048);
            if (body.size() != 8 || name.isBlank() || !body.path("allowed").isArray()
                    || !body.path("enabled").isBoolean()) throw new IllegalArgumentException();
            secret = credential(body, old);
            replaced = old != null && (!body.get("token").textValue().isEmpty() || !url.equals(old.service.url));
            String id = old == null ? "m" + UUID.randomUUID().toString().replace("-", "").substring(0, 12) : old.service.id;
            var allowed = new LinkedHashSet<String>();
            for (var entry : body.get("allowed"))
                if (!entry.isTextual() || !allowed.add(entry.textValue())) throw new IllegalArgumentException();
            // Narrowing grants must still work during a remote outage.
            var tools = old != null && !replaced && old.service.allowed.size() > allowed.size() && old.service.allowed.containsAll(allowed)
                    ? old.service.tools : new McpDiscovery(url, secret, mock).discover();
            next = new Service(id, old == null ? 1 : old.service.version + 1, name, url,
                    body.get("enabled").booleanValue(), !secret.isEmpty(), tools, List.copyOf(allowed));
            if (allowed.stream().anyMatch(tool -> next.tool(tool) == null))
                throw new Registry.Conflict("请先重新发现可用工具");
            for (String key : referencedTools) {
                if (old == null || !key.startsWith(id + ".")) continue;
                String tool = key.substring(id.length() + 1);
                if (!old.service.url.equals(url) || !Objects.equals(next.tool(tool), old.service.tool(tool)))
                    throw new Registry.Conflict("该工具仍被引用，请先解除绑定再修改服务地址或工具定义");
            }
        } else {
            if (old == null || body.size() != 3 || !Set.of("enable", "disable", "delete").contains(action))
                throw new IllegalArgumentException();
            var s = old.service;
            deleted = action.equals("delete");
            if (deleted && referencedTools.stream().anyMatch(k -> k.startsWith(s.id + ".")))
                throw new Registry.Conflict("该服务仍被引用，请先解除工具绑定");
            secret = deleted ? "" : token(old);
            next = new Service(s.id, s.version + 1, s.name, s.url, action.equals("enable"), !secret.isEmpty(), s.tools, s.allowed);
        }
        synchronized (this) {
            if (old != expected(body)) throw new Registry.Conflict("MCP 服务已变化，请刷新后重试");
            var updated = new ArrayList<>(history);
            updated.add(new Entry(next, secret.isEmpty() ? "" : store.seal(purpose(next), secret), replaced, deleted));
            Registry.save(file, updated);
            history = updated;
            return view();
        }
    }

    synchronized Map<String, Integer> pin(List<String> selected) {
        if (selected.size() > 8 || new HashSet<>(selected).size() != selected.size()) throw new IllegalArgumentException();
        var current = current();
        var pins = new HashMap<String, Integer>();
        for (var key : selected) {
            if (Capabilities.TOOL.equals(key)) continue;
            String[] parts = key.split("\\.", 2);
            var entry = current.get(parts[0]);
            if (parts.length != 2 || entry == null || !entry.service.enabled || !entry.service.allowed.contains(parts[1]))
                throw new Registry.Conflict("MCP 工具未授权或服务不可用");
            pins.put(key, entry.service.version);
        }
        return Map.copyOf(pins);
    }

    synchronized Map<String, String> environment(List<String> selected) throws IOException {
        return environment(selected, pin(selected));
    }

    synchronized Map<String, String> environment(List<String> selected, Map<String, Integer> pins) throws IOException {
        var config = JSON.createObjectNode();
        for (String key : selected) {
            if (Capabilities.TOOL.equals(key)) continue;
            var parts = key.split("\\.", 2);
            if (parts.length != 2 || !pins.containsKey(key)) throw new Registry.Conflict("缺少 MCP 工具版本");
            Entry original = null;
            for (Entry item : history) {
                Service s = item.service;
                if (!s.id.equals(parts[0]) || s.version < pins.get(key)) continue;
                if (s.version == pins.get(key) && s.enabled) original = item;
                if (original == null || item.deleted || !s.allowed.contains(parts[1])
                        || item != original && (item.credentialChanged || !s.tool(parts[1]).equals(original.service.tool(parts[1]))))
                    throw new Registry.Conflict("MCP 工具授权已撤销");
            }
            if (original == null) throw new Registry.Conflict("找不到绑定的 MCP 服务版本");
            config.set(key, JSON.valueToTree(Map.of("url", original.service.url, "token", token(original),
                    "tool", original.service.tool(parts[1]))));
        }
        if (config.isEmpty()) return Map.of();
        String json = JSON.writeValueAsString(config);
        if (json.length() > 24576) throw new Registry.Conflict("MCP 工具定义过大，请减少绑定");
        return Map.of("KUMO_MCP_CONFIG", json);
    }
}
