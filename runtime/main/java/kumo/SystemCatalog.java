package kumo;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.nio.file.*;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiConsumer;
import java.util.stream.Collectors;
import static java.nio.charset.StandardCharsets.UTF_8;
import static kumo.Access.*;
import kumo.BusinessDirectory.Node;
import kumo.BusinessDirectory.Project;

/** Generated business credentials and bindings live together. The built-in and legacy ledgers stay intact. */
final class SystemCatalog {
    record SystemView(String id, String code, String name, String description, String directoryUrl, String detailUrl,
                      int version, boolean enabled, boolean hasKey, boolean builtin, boolean legacy) {}
    record Binding(String appId, String projectId, String projectName, String node, String nodeName,
                   String agentId, String environmentId) {}
    private record Stored(SystemView system, int generation, String sealed, List<Binding> bindings) {
        App app() {
            List<Route> routes = bindings.stream().map(b -> new Route(b.projectId, b.node, b.agentId,
                    "*", true, true, b.environmentId)).toList();
            // Fixed concurrency limits belong to each environment. No independent per-system ceiling.
            return new App(system.id, "managed:" + generation + ":" + system.version,
                    system.enabled && system.hasKey, Integer.MAX_VALUE, routes, null);
        }
    }
    private record Cached(String url, List<Project> projects) {}
    private static final SecureRandom RANDOM = new SecureRandom();
    private final Path file;
    private final CredentialStore credentials;
    private final BusinessDirectory business;
    private final Map<String, Cached> directories = new ConcurrentHashMap<>();
    private volatile List<Stored> entries;

    SystemCatalog(Path data, CredentialStore store) throws IOException {
        this(data, store, System.getenv());
    }

    SystemCatalog(Path data, CredentialStore store, Map<String,String> env) throws IOException {
        credentials = store;
        business = new BusinessDirectory(env);
        file = data.resolve("systems.json");
        reload();
        MysqlCatalog.onRefresh(data, this::reload);
    }

    private synchronized void reload() throws IOException {
        List<Stored> next = MysqlCatalog.exists(file) ? List.of(MysqlCatalog.read(file, Stored[].class)) : List.of();
        for (var entry : next) if (entry.system.hasKey) secret(entry);
        if (!next.equals(entries)) directories.clear();
        entries = next;
    }

    private static String purpose(String id, int generation) { return "system:v1:" + id + ":" + generation; }
    private String secret(Stored entry) throws IOException {
        return credentials.open(purpose(entry.system.id, entry.generation), entry.sealed);
    }

    private Stored find(String id) {
        return entries.stream().filter(e -> e.system.id.equals(id)).findFirst().orElse(null);
    }
    boolean managed(String id) { return find(id) != null; }
    Map<String,String> names() {
        return entries.stream().collect(Collectors.toUnmodifiableMap(e -> e.system.id, e -> e.system.name));
    }
    List<App> applications() { return entries.stream().map(Stored::app).toList(); }
    Binding binding(String appId, String projectId, String node) {
        var entry = find(appId);
        if (entry == null) return null;
        return entry.bindings.stream().filter(b -> b.projectId.equals(projectId) && b.node.equals(node)).findFirst().orElse(null);
    }
    static String generation(App app) {
        return app.credential() != null && app.credential().startsWith("managed:") ? app.credential().split(":")[1] : "";
    }

    App authorize(String authorization) {
        if (authorization == null || !authorization.startsWith("Bearer kumo_")) return null;
        var supplied = authorization.substring(7).getBytes(UTF_8);
        for (var entry : entries) {
            if (!entry.system.enabled || !entry.system.hasKey) continue;
            try {
                if (MessageDigest.isEqual(supplied, secret(entry).getBytes(UTF_8))) return entry.app();
            } catch (IOException failed) {
                throw new Denied(503, "业务凭证不可用");
            }
        }
        return null;
    }

    List<Target> resolve(App app, Request request) {
        var entry = find(app.id());
        if (entry == null || !app.enabled() || !entry.app().equals(app)) throw new Denied(403, "接入配置已变化");
        var selected = request.node() == null ? null : binding(app.id(), request.projectId(), request.node());
        var targets = business.resolve(entry.system.detailUrl, app, request,
                selected == null ? request.node() : selected.nodeName());
        if (find(app.id()) != entry) throw new Denied(409, "接入配置已变化，请重新提交");
        return targets;
    }

    Object handle(String path, JsonNode body, List<App> legacy, int legacyVersion,
                  BiConsumer<String,String> checkBinding) throws IOException {
        if (body == null && (path.equals("/systems") || path.equals("/bindings")))
            return snapshot(path.equals("/bindings"), legacy, legacyVersion);
        if (body == null || !body.isObject()) throw new Denied(400, "请检查参数");
        return switch (path) {
            case "/systems" -> change(body, legacy);
            case "/systems/test" -> test(body);
            case "/systems/directory" -> Map.of("projects", directory(text(body, "appId", 120), legacy));
            case "/bindings" -> bind(body, checkBinding);
            default -> throw new Denied(404, "未找到接口");
        };
    }

    private Object snapshot(boolean compact, List<App> legacy, int version) {
        var systems = new ArrayList<SystemView>();
        var bindings = new ArrayList<Binding>();
        for (var app : legacy) {
            boolean builtin = app.id().equals("sample");
            systems.add(new SystemView(app.id(), app.id(), builtin ? "Demo" : app.id(), "", "", "",
                    version, app.enabled(), false, builtin, !builtin));
            for (var r : app.routes()) {
                bindings.add(new Binding(app.id(), r.projectId(), builtin ? projectName(r.projectId()) : r.projectId(),
                        r.node(), builtin ? nodeName(r.node()) : r.node(), r.agentId(), r.environmentId()));
            }
        }
        for (var entry : entries) {
            systems.add(entry.system);
            bindings.addAll(entry.bindings);
        }
        if (!compact) return Map.of("systems", systems);
        return Map.of("systems", systems.stream().map(s -> Map.of("id", s.id, "name", s.name, "version", s.version,
                "enabled", s.enabled, "builtin", s.builtin, "legacy", s.legacy)).toList(), "bindings", bindings);
    }

    String nodeLabel(String app, Route route) {
        var saved = binding(app, route.projectId(), route.node());
        if (saved != null) return saved.projectName + " · " + saved.nodeName;
        if (app.equals("sample")) return projectName(route.projectId()) + " · " + nodeName(route.node());
        return route.projectId() + " · " + route.node();
    }

    String auditName(String id) {
        var entry = find(id);
        if (entry == null) return id.equals("sample") ? "Demo" : id;
        return entry.system.name.matches("[\\p{L}\\p{N}_. -]{1,60}")
                ? entry.system.name + " (" + entry.system.code + ")" : entry.system.code;
    }

    private static String projectName(String id) {
        return switch (id) { case "shopdemo" -> "订单示例"; default -> id; };
    }
    private static String nodeName(String id) {
        return switch (id) { case "analysis" -> "需求分析"; case "design" -> "技术设计"; default -> id; };
    }
    private List<Project> directory(String id, List<App> legacy) {
        var entry = find(id);
        if (entry != null && !entry.system.directoryUrl.isEmpty()) {
            var url = entry.system.directoryUrl;
            var projects = business.projects(url);
            if (find(id) != entry) throw new Registry.Conflict("系统已更新，请重新选择");
            directories.put(id, new Cached(url, projects));
            return projects;
        }
        if (entry != null) throw new Registry.Conflict("请先在接入系统中配置业务目录接口");
        var app = legacy.stream().filter(item -> item.id().equals(id)).findFirst()
                .orElseThrow(() -> new Denied(404, "未找到接入系统"));
        boolean builtin = id.equals("sample");
        var groups = new TreeMap<String, Set<String>>();
        if (builtin) for (var project : Set.of(ExampleAccess.PROJECT))
            groups.put(project, new LinkedHashSet<>(List.of("analysis", "design")));
        for (var route : app.routes())
            groups.computeIfAbsent(route.projectId(), ignored -> new LinkedHashSet<>()).add(route.node());
        return groups.entrySet().stream().map(e -> new Project(e.getKey(), builtin ? projectName(e.getKey()) : e.getKey(),
                e.getValue().stream().map(n -> new Node(n, builtin ? nodeName(n) : n)).toList())).toList();
    }

    private Object test(JsonNode body) {
        String url = text(body, "url", 2048);
        return switch (text(body, "kind", 20)) {
            case "directory" -> Map.of("projects", business.projects(url));
            case "detail" -> {
                String project = text(body, "projectId", 120), id = text(body, "requirementId", 120);
                var result = business.detail(url, project, id);
                yield Map.of("projectId", project, "requirementId", id, "title", result.title(), "nodes", result.nodes());
            }
            default -> throw new Denied(400, "请选择业务目录或业务详情");
        };
    }

    private static String text(JsonNode body, String field, int max) {
        var value = body.path(field).textValue();
        require(value != null && value.length() <= max && UTF_8.newEncoder().canEncode(value)
                && value.chars().noneMatch(Character::isISOControl));
        return value.strip();
    }

    private Stored checked(String id, JsonNode body) {
        var old = find(id);
        if (old == null || !body.path("version").isInt() || old.system.version != body.get("version").intValue())
            throw new Registry.Conflict("接入系统或绑定已更新，请刷新后重新操作");
        return old;
    }

    private void save(Stored prior, Stored next) throws IOException {
        var updated = new ArrayList<>(entries);
        if (prior == null) updated.add(next);
        else updated.set(updated.indexOf(prior), next);
        Registry.save(file, updated);
        entries = List.copyOf(updated);
    }

    private synchronized Object change(JsonNode body, List<App> legacy) throws IOException {
        String id = text(body, "id", 120), action = text(body, "action", 16);
        boolean creating = id.isEmpty();
        if (creating) require(action.equals("save") && body.path("version").isInt() && body.get("version").intValue() == 0);
        Stored old = creating ? null : checked(id, body);
        var before = creating ? null : old.system;
        String name, code, description, directoryUrl, detailUrl;
        boolean enabled;
        if (action.equals("save")) {
            require(body.size() == 9 && body.path("enabled").isBoolean());
            name = text(body, "name", 60);
            code = text(body, "code", 40);
            description = text(body, "description", 500);
            directoryUrl = text(body, "directoryUrl", 2048);
            detailUrl = text(body, "detailUrl", 2048);
            require(!name.isEmpty() && code.matches("[a-zA-Z][a-zA-Z0-9_-]{0,39}"));
            if (legacy.stream().anyMatch(a -> a.id().equalsIgnoreCase(code)) ||
                    entries.stream().anyMatch(e -> e != old && e.system.code.equalsIgnoreCase(code)))
                throw new Registry.Conflict("系统编码已存在");
            business.validate(directoryUrl, detailUrl);
            enabled = body.get("enabled").booleanValue();
        } else {
            require(body.size() == 3 && Set.of("enable","disable","rotate","revoke").contains(action));
            name = before.name;
            code = before.code;
            description = before.description;
            directoryUrl = before.directoryUrl;
            detailUrl = before.detailUrl;
            enabled = action.equals("enable") || before.enabled && !action.equals("disable");
        }
        boolean issue = creating || action.equals("rotate");
        String key = null;
        int generation = creating ? 1 : old.generation + (issue || action.equals("revoke") ? 1 : 0);
        String sealed;
        if (issue) {
            if (creating) id = "app_" + UUID.randomUUID().toString().replace("-", "");
            byte[] bytes = new byte[32];
            RANDOM.nextBytes(bytes);
            key = "kumo_" + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
            sealed = credentials.seal(purpose(id, generation), key);
        } else sealed = action.equals("revoke") ? "" : old.sealed;
        var view = new SystemView(id, code, name, description, directoryUrl, detailUrl, creating ? 1 : before.version + 1,
                enabled, !sealed.isEmpty(), false, false);
        save(old, new Stored(view, generation, sealed, creating ? List.of() : old.bindings));
        if (!creating && !directoryUrl.equals(before.directoryUrl)) directories.remove(id);
        return issue ? Map.of("system", view, "apiKey", key) : Map.of("system", view);
    }

    private synchronized Object bind(JsonNode body, BiConsumer<String,String> checkBinding) throws IOException {
        String id = text(body, "appId", 120), action = text(body, "action", 16);
        var old = checked(id, body);
        var s = old.system;
        String project = text(body, "projectId", 120), node = text(body, "node", 120);
        identifier(project);
        identifier(node);
        var existing = binding(id, project, node);
        require(Set.of("create","edit","delete").contains(action));
        if (action.equals("create") ? existing != null : existing == null)
            throw new Registry.Conflict(existing != null ? "节点已绑定，请编辑现有绑定" : "绑定已移除，请刷新");
        var bindings = new ArrayList<>(old.bindings);
        if (existing != null) bindings.remove(existing);
        if (!action.equals("delete")) {
            String agent = text(body,"agentId",120), env = text(body,"environmentId",120);
            identifier(agent);
            identifier(env);
            String projectName, nodeName;
            var cached = directories.get(id);
            if (cached != null && cached.url.equals(s.directoryUrl)) {
                var selected = cached.projects.stream().filter(p -> p.projectId().equals(project)).findFirst()
                        .orElseThrow(() -> new Registry.Conflict("项目不在业务目录中"));
                projectName = selected.projectName();
                nodeName = selected.nodes().stream().filter(n -> n.id().equals(node)).findFirst()
                        .orElseThrow(() -> new Registry.Conflict("节点不在项目中")).name();
            } else if (existing != null) {
                projectName = existing.projectName;
                nodeName = existing.nodeName;
            } else throw new Registry.Conflict("请重新选择系统，读取业务目录后再绑定");
            checkBinding.accept(agent, env);
            bindings.add(new Binding(id, project, projectName, node, nodeName, agent, env));
        }
        var view = new SystemView(s.id, s.code, s.name, s.description, s.directoryUrl, s.detailUrl,
                s.version + 1, s.enabled, s.hasKey, false, false);
        save(old, new Stored(view, old.generation, old.sealed, List.copyOf(bindings)));
        return Map.of("version", view.version);
    }
}
