package kumo;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.nio.file.*;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

import static java.nio.charset.StandardCharsets.UTF_8;

/** Connection checks never publish a configuration. A running job reopens its exact revision. */
final class ClusterCatalog {
    private static final String LOCAL = "in-cluster";
    record Health(Boolean connected, String checkedAt, String serverVersion, String message) {}
    record View(String id, String name, int version, boolean builtin, boolean enabled, String context,
                List<String> contexts, String namespace, Boolean connected, String checkedAt,
                String serverVersion, String message) {}
    record Pin(String id, int version) {}
    private record Saved(String id, String name, int version, boolean enabled, String context,
                         List<String> contexts, String namespace, String destination, String sealed) {
        boolean builtin() { return id.equals(LOCAL); }
        String purpose() { return "cluster:v1:" + id + ":" + version + ":" + destination + ":" + context; }
        Pin pin() { return new Pin(id, version); }
    }

    private final Path file, account;
    private final CredentialStore credentials;
    private final List<String> kubectl;
    private final String server;
    private final Map<Pin, Health> health = new ConcurrentHashMap<>();
    private volatile List<Saved> entries;

    ClusterCatalog(Path data, CredentialStore store) throws IOException {
        this(data, store, Path.of("/var/run/secrets/kubernetes.io/serviceaccount"), System.getenv(), List.of("kubectl"));
    }

    ClusterCatalog(Path data, CredentialStore store, Path account, Map<String, String> env, List<String> kubectl)
            throws IOException {
        file = data.resolve("clusters.json");
        credentials = store;
        this.account = account;
        this.kubectl = List.copyOf(kubectl);
        String host = env.get("KUBERNETES_SERVICE_HOST");
        String port = env.getOrDefault("KUBERNETES_SERVICE_PORT_HTTPS", env.getOrDefault("KUBERNETES_SERVICE_PORT", "443"));
        if (host != null && !host.isBlank() && Files.isReadable(account.resolve("token")) &&
                Files.isReadable(account.resolve("ca.crt")) && Files.isReadable(account.resolve("namespace"))) {
            server = "https://" + (host.contains(":") ? "[" + host + "]" : host) + ":" + port;
        } else server = null;
        reload();
        MysqlCatalog.onRefresh(data, this::reload);
    }

    private synchronized void reload() throws IOException {
        var saved = new ArrayList<Saved>();
        if (MysqlCatalog.exists(file)) saved.addAll(List.of(MysqlCatalog.read(file, Saved[].class)));
        if (server != null && saved.stream().noneMatch(Saved::builtin)) {
            String namespace = Files.readString(account.resolve("namespace")).strip();
            saved.addFirst(new Saved(LOCAL, "Server 所在集群", 1, true, LOCAL, List.of(LOCAL),
                    namespace, digest(server), ""));
        }
        entries = List.copyOf(saved);
    }

    private static String digest(String server) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(server.getBytes(UTF_8))); }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }

    private boolean visible(Saved entry) {
        return !entry.builtin() || server != null && digest(server).equals(entry.destination);
    }

    private List<Saved> current() {
        var latest = new LinkedHashMap<String, Saved>();
        for (var entry : entries) if (visible(entry)) latest.put(entry.id, entry);
        return List.copyOf(latest.values());
    }

    private Saved latest(String id) {
        return current().stream().filter(c -> id.equals(c.id)).findFirst()
                .orElseThrow(() -> new Registry.Conflict("集群不存在或当前部署无法访问"));
    }

    Pin pin(String id) {
        var entry = latest(id);
        if (!entry.enabled) throw new Registry.Conflict("集群已停用");
        return entry.pin();
    }

    private String original(Saved entry) throws IOException {
        if (!entry.builtin()) return credentials.open(entry.purpose(), entry.sealed);
        // Projected service account tokens rotate. Read the trusted mount only when needed.
        var ca = Base64.getEncoder().encodeToString(Files.readAllBytes(account.resolve("ca.crt")));
        var token = Files.readString(account.resolve("token")).strip();
        return Access.JSON.writeValueAsString(Map.of("apiVersion", "v1", "kind", "Config",
                "clusters", List.of(Map.of("name", LOCAL, "cluster", Map.of("server", server, "certificate-authority-data", ca))),
                "contexts", List.of(Map.of("name", LOCAL, "context", Map.of("cluster", LOCAL, "user", LOCAL, "namespace", entry.namespace))),
                "users", List.of(Map.of("name", LOCAL, "user", Map.of("token", token)))));
    }

    ClusterTarget open(String id, int version) throws IOException {
        var entry = entries.stream().filter(s -> s.id.equals(id) && s.version == version && visible(s)).findFirst()
                .orElseThrow(() -> new Registry.Conflict("找不到指定的集群版本"));
        var kube = KubeConfig.parse(original(entry));
        return new ClusterTarget(kubectl, kube, kube.select(entry.context), false);
    }

    private View view(Saved entry) {
        var h = health.getOrDefault(entry.pin(), new Health(null, "", "", "尚未检查"));
        return new View(entry.id, entry.name, entry.version, entry.builtin(), entry.enabled, entry.context,
                entry.contexts, entry.namespace, h.connected, h.checkedAt, h.serverVersion, h.message);
    }

    List<View> list() { return current().stream().map(this::view).toList(); }

    private Health probe(Saved entry, KubeConfig kube, String context) {
        var result = ClusterTarget.probe(kubectl, kube, context);
        if (entry != null && context.equals(entry.context) && entries.contains(entry)) health.put(entry.pin(), result);
        return result;
    }

    void refresh() {
        for (var entry : current()) {
            if (Thread.currentThread().isInterrupted()) return;
            if (!entry.enabled) continue;
            try { probe(entry, KubeConfig.parse(original(entry)), entry.context); }
            catch (IOException | IllegalArgumentException bad) {
                health.put(entry.pin(), new Health(false, java.time.Instant.now().toString(), "", "无法读取集群配置"));
            }
        }
    }

    private static String field(JsonNode body, String key) {
        if (!body.has(key)) return "";
        if (!body.get(key).isTextual()) throw new IllegalArgumentException("请检查集群字段");
        return body.get(key).textValue();
    }

    Object handle(String route, JsonNode body, Collection<String> references) throws IOException {
        if (body == null && "/clusters".equals(route)) return Map.of("clusters", list());
        if (body == null || !body.isObject()) throw new IllegalArgumentException("请检查集群参数");
        String supplied = field(body, "kubeconfig");
        if (route.equals("/clusters/contexts")) return KubeConfig.parse(supplied).choices;
        String id = field(body, "id"), context = field(body, "context");
        Saved old = id.isEmpty() ? null : latest(id);
        if (old != null && (!body.path("version").isInt() || old.version != body.get("version").intValue()))
            throw new Registry.Conflict("集群已更新，请重新加载");
        if (route.equals("/clusters/delete")) return delete(old, references);
        if (old != null && old.builtin() && (!supplied.isBlank() || !context.isEmpty() && !LOCAL.equals(context)))
            throw new IllegalArgumentException("内置集群不支持替换配置");
        boolean reuse = old != null && supplied.isBlank();
        String source = reuse ? original(old) : supplied;
        var kube = KubeConfig.parse(source);
        String chosen = kube.select(reuse && context.isEmpty() ? old.context : context);
        if (route.equals("/clusters/test")) return probe(reuse ? old : null, kube, chosen);
        if (!route.equals("/clusters") || !body.path("version").isInt() || !body.path("enabled").isBoolean()
                || old == null && body.get("version").intValue() != 0) throw new IllegalArgumentException("请检查集群参数");
        String name = field(body, "name").strip();
        if (name.isEmpty() || name.length() > 60 || name.chars().anyMatch(Character::isISOControl)
                || old != null && old.builtin() && !old.name.equals(name)) throw new IllegalArgumentException("请检查集群名称");
        boolean enabled = body.get("enabled").booleanValue();
        boolean disableOnly = reuse && !enabled && old.context.equals(chosen);
        Health tested = disableOnly ? health.get(old.pin()) : probe(null, kube, chosen);
        if (!disableOnly && !tested.connected) throw new Registry.Conflict(tested.message);
        var next = new Saved(old == null ? UUID.randomUUID().toString() : id, name, old == null ? 1 : old.version + 1,
                enabled, chosen, kube.choices.contexts(), kube.namespace(chosen), digest(kube.server(chosen)), "");
        if (!next.builtin()) {
            next = new Saved(next.id, name, next.version, enabled, chosen, next.contexts, next.namespace, next.destination,
                    credentials.seal(next.purpose(), source));
        }
        return publish(old, next, tested);
    }

    private synchronized View publish(Saved old, Saved next, Health tested) throws IOException {
        if (old != null && latest(old.id) != old) throw new Registry.Conflict("集群已更新，请重新加载");
        if (current().stream().anyMatch(s -> !s.id.equals(next.id) && s.name.equalsIgnoreCase(next.name)))
            throw new Registry.Conflict("集群名称已存在");
        var updated = new ArrayList<>(entries);
        updated.add(next);
        Registry.save(file, updated);
        entries = List.copyOf(updated);
        if (tested != null) health.put(next.pin(), tested);
        return view(next);
    }

    private synchronized Object delete(Saved old, Collection<String> references) throws IOException {
        if (old == null || old.builtin()) throw new IllegalArgumentException("不能删除内置集群");
        if (latest(old.id) != old) throw new Registry.Conflict("集群已更新，请重新加载");
        if (!references.isEmpty()) throw new Registry.Conflict("仍有关联引用 " + String.join("、", references));
        var kept = entries.stream().filter(s -> !s.id.equals(old.id)).toList();
        Registry.save(file, kept);
        entries = kept;
        health.keySet().removeIf(pin -> pin.id.equals(old.id));
        return Map.of("id", old.id);
    }
}
