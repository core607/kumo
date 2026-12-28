package kumo;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.StringReader;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import org.yaml.snakeyaml.events.Event;

/** Only the selected context, with inline credentials, reaches kubectl. Never pass user YAML to a CLI. */
final class KubeConfig {
    static final int LIMIT = 256 * 1024;
    record Choices(List<String> contexts, String context) {}
    private final Map<String, JsonNode> clusters, users, contexts;
    final Choices choices;

    static KubeConfig parse(String input) {
        try {
            check(input != null && input.length() <= LIMIT && input.getBytes(StandardCharsets.UTF_8).length <= LIMIT);
            var options = new LoaderOptions();
            options.setAllowDuplicateKeys(false);
            options.setMaxAliasesForCollections(0);
            options.setNestingDepthLimit(12);
            options.setCodePointLimit(LIMIT);
            var yaml = new Yaml(new SafeConstructor(options));
            int count = 0;
            for (var event : yaml.parse(new StringReader(input)))
                check(++count <= 8192 && !event.is(Event.ID.Alias));
            Object document = yaml.load(input);
            return new KubeConfig(Access.JSON.valueToTree(document));
        } catch (RuntimeException invalid) {
            // YAML and URI parser errors can contain the input, including credentials.
            throw new IllegalArgumentException("请检查 kubeconfig 格式、HTTPS 地址和上下文。仅支持内嵌证书或 Token。");
        }
    }

    private KubeConfig(JsonNode config) {
        fields(config, "apiVersion", "kind", "preferences", "clusters", "users", "contexts", "current-context");
        check("v1".equals(text(config, "apiVersion")) && "Config".equals(text(config, "kind")));
        if (config.hasNonNull("preferences")) fields(config.get("preferences"));
        clusters = named(config, "cluster");
        users = named(config, "user");
        contexts = named(config, "context");
        for (var cluster : clusters.values()) {
            fields(cluster, "server", "certificate-authority-data", "insecure-skip-tls-verify");
            var uri = URI.create(text(cluster, "server"));
            check("https".equals(uri.getScheme()) && uri.getHost() != null && uri.getUserInfo() == null
                    && uri.getQuery() == null && uri.getFragment() == null && uri.getPort() != 0 && uri.getPort() <= 65535);
            if (cluster.has("insecure-skip-tls-verify")) check(cluster.get("insecure-skip-tls-verify").isBoolean()
                    && !cluster.get("insecure-skip-tls-verify").booleanValue());
            if (cluster.has("certificate-authority-data")) data(cluster, "certificate-authority-data");
        }
        for (var user : users.values()) {
            fields(user, "token", "client-certificate-data", "client-key-data");
            if (user.has("token")) check(user.size() == 1 && text(user, "token").matches("[a-zA-Z0-9_.~+/=-]+"));
            else {
                data(user, "client-certificate-data");
                data(user, "client-key-data");
            }
        }
        for (var ctx : contexts.values()) {
            fields(ctx, "cluster", "user", "namespace");
            check(clusters.containsKey(text(ctx, "cluster")) && users.containsKey(text(ctx, "user")));
            if (ctx.has("namespace")) check(text(ctx, "namespace").matches("[a-z0-9](?:[-a-z0-9]{0,61}[a-z0-9])?"));
        }
        String current = config.path("current-context").textValue();
        check(!config.has("current-context") || current != null);
        check(current == null || current.isEmpty() || contexts.containsKey(current));
        var names = List.copyOf(contexts.keySet());
        choices = new Choices(names, names.size() == 1 ? names.getFirst() : Objects.toString(current, ""));
    }

    private static Map<String, JsonNode> named(JsonNode config, String key) {
        var result = new LinkedHashMap<String, JsonNode>();
        var entries = config.path(key + "s");
        check(entries.isArray() && !entries.isEmpty() && entries.size() <= 128);
        for (var entry : entries) {
            fields(entry, "name", key);
            String name = text(entry, "name");
            check(name.length() <= 180 && result.putIfAbsent(name, entry.path(key)) == null);
        }
        return result;
    }

    private static void check(boolean ok) { if (!ok) throw new IllegalArgumentException(); }
    private static void fields(JsonNode node, String... allowed) {
        check(node.isObject());
        var permitted = Set.of(allowed);
        node.fieldNames().forEachRemaining(name -> check(permitted.contains(name)));
    }
    private static String text(JsonNode node, String key) {
        String value = node.path(key).textValue();
        check(value != null && !value.isBlank() && value.chars().noneMatch(Character::isISOControl));
        return value;
    }
    private static void data(JsonNode node, String key) {
        String value = node.path(key).textValue();
        check(value != null && Base64.getDecoder().decode(value.replace("\n", "").replace("\r", "")).length > 0);
    }

    String select(String context) {
        String chosen = context.isEmpty() ? choices.context : context;
        if (!contexts.containsKey(chosen)) throw new IllegalArgumentException("请选择有效的上下文");
        return chosen;
    }

    String namespace(String context) { return contexts.get(context).path("namespace").asText("default"); }
    private JsonNode cluster(String context) { return clusters.get(text(contexts.get(context), "cluster")); }
    String server(String context) { return text(cluster(context), "server"); }
    byte[] isolated(String context, boolean anonymous) throws java.io.IOException {
        var selected = contexts.get(context);
        return Access.JSON.writeValueAsBytes(Map.of("apiVersion", "v1", "kind", "Config", "current-context", "selected",
                "clusters", List.of(Map.of("name", "target", "cluster", cluster(context))),
                "contexts", List.of(Map.of("name", "selected", "context",
                        Map.of("cluster", "target", "user", "client", "namespace", namespace(context)))),
                // 1.24 prompts for a password on an empty user and consumes the SSAR body on stdin.
                "users", List.of(Map.of("name", "client", "user", anonymous
                        ? Map.of("token", "kumo-invalid-control-" + UUID.randomUUID()) : users.get(text(selected, "user"))))));
    }
}
