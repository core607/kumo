package kumo;

import com.fasterxml.jackson.databind.JsonNode;
import java.net.URI;
import java.net.http.*;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import static kumo.Access.*;

/** Only deployment-owned origins and their matching credentials can leave the server. */
record Lookup(String service, String path, String projectField, String idField, String titleField,
              String nodesField, String revisionField, String stateField, Set<String> states,
              String materialField, String artifactField) {
    Lookup {
        require(service != null && service.matches("[A-Z][A-Z0-9_]{0,39}"));
        require(path != null && path.length() < 500 && path.startsWith("/") && !path.startsWith("//")
                && !path.contains("..") && path.contains("{projectId}") && path.contains("{requirementId}")
                && path.replace("{projectId}", "p").replace("{requirementId}", "r").matches("/[a-zA-Z0-9_./-]+"));
        for (String field : new String[]{projectField, idField, titleField, nodesField, revisionField})
            require(valid(field));
        if (stateField != null) require(valid(stateField) && states != null && !states.isEmpty());
        else require(states == null || states.isEmpty());
        if (materialField != null) require(valid(materialField));
        if (artifactField != null) require(valid(artifactField) && materialField == null);
    }

    private static boolean valid(String field) {
        return field != null && field.length() < 160 && field.matches("[a-zA-Z0-9_-]+(\\.[a-zA-Z0-9_-]+)*");
    }

    private static JsonNode at(JsonNode root, String field) {
        for (String key : field.split("\\.")) root = root.path(key);
        return root;
    }

    private static String value(JsonNode root, String field, int limit) {
        var v = at(root, field);
        if ((!v.isTextual() && !v.isIntegralNumber()) || v.asText().isBlank() || v.asText().length() > limit)
            throw unavailable();
        return v.asText();
    }

    List<Target> resolve(App app, Request request) {
        String scope = request.projectId();
        if (!app.owns(scope)) throw new Denied(403, "项目未授权");
        if (request.node() != null) app.route(scope, request.node());
        JsonNode root = fetch(request);
        if (!scope.equals(value(root, projectField, 120))
                || !request.requirementId().equals(value(root, idField, 120))) throw unavailable();
        if (stateField != null && !states.contains(value(root, stateField, 120)))
            throw new Denied(409, "当前状态不可执行");
        String title = value(root, titleField, 500);
        String revision = value(root, revisionField, 120);
        JsonNode raw = at(root, nodesField);
        var current = new ArrayList<JsonNode>();
        if (raw.isArray()) raw.forEach(current::add);
        else current.add(raw);
        if (current.isEmpty() || current.size() > 16) throw unavailable();
        var selected = new ArrayList<Target>();
        var nodes = new HashSet<String>();
        for (var node : current) {
            if (!node.isTextual() || node.textValue().isBlank() || !nodes.add(node.textValue())) throw unavailable();
            if (request.node() != null && !request.node().equals(node.textValue())) continue;
            var route = app.route(scope, node.textValue());
            String material = route.allowMaterial() && materialField != null ? value(root, materialField, 64000) : "";
            String ref = route.source() != null && artifactField != null ? value(root, artifactField, 120) : null;
            if (request.artifactId() != null && !request.artifactId().equals(ref))
                throw new Denied(403, "交接版本未获授权");
            selected.add(new Target(route.node(), title, revision, material, ref));
        }
        if (selected.isEmpty()) throw new Denied(409, "指定节点已不在可执行范围");
        return selected;
    }

    static Denied unavailable() {
        return new Denied(502, "业务查询失败，请检查服务、授权和字段映射");
    }

    private JsonNode fetch(Request request) {
        try {
            String origin = System.getenv("KUMO_ORIGIN_" + service);
            if (origin == null) throw unavailable();
            URI base = URI.create(origin);
            if (base.getHost() == null || base.getRawUserInfo() != null || base.getRawQuery() != null
                    || base.getRawFragment() != null || !base.getRawPath().isEmpty()
                    || !("https".equals(base.getScheme()) || "http".equals(base.getScheme())
                    && "127.0.0.1".equals(base.getHost()))) throw unavailable();
            String relative = path.replace("{projectId}", request.projectId())
                    .replace("{requirementId}", request.requirementId());
            var get = HttpRequest.newBuilder(URI.create(origin + relative))
                    .header("Accept", "application/json").timeout(Duration.ofSeconds(5));
            String token = System.getenv("KUMO_UPSTREAM_" + service);
            if (token != null && !token.isBlank()) get.header("Authorization", "Bearer " + token);
            var response = CLIENT.sendAsync(get.GET().build(), info -> new LimitedBody())
                    .orTimeout(6, TimeUnit.SECONDS).get();
            if (response.statusCode() != 200) throw unavailable();
            return JSON.readTree(response.body());
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw unavailable();
        } catch (Exception failed) {
            throw unavailable();
        }
    }

    private static final HttpClient CLIENT = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3))
            .followRedirects(HttpClient.Redirect.NEVER).build();

    private static final class LimitedBody implements HttpResponse.BodySubscriber<byte[]> {
        final HttpResponse.BodySubscriber<byte[]> delegate = HttpResponse.BodySubscribers.ofByteArray();
        Flow.Subscription subscription;
        int remaining = 512 * 1024;
        public CompletionStage<byte[]> getBody() { return delegate.getBody(); }
        public void onSubscribe(Flow.Subscription current) {
            subscription = current;
            delegate.onSubscribe(current);
        }
        public void onComplete() { delegate.onComplete(); }
        public void onError(Throwable failure) { delegate.onError(failure); }
        public void onNext(List<ByteBuffer> buffers) {
            for (var buf : buffers) {
                if ((remaining -= buf.remaining()) < 0) {
                    subscription.cancel();
                    delegate.onError(unavailable());
                    return;
                }
            }
            delegate.onNext(buffers);
        }
    }
}
