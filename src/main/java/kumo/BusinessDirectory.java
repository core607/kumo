package kumo;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.net.URI;
import java.net.http.*;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import static kumo.Access.*;

/** One read-only directory request per selection. No caller headers are forwarded. */
final class BusinessDirectory {
    record Node(String id, String name) {}
    record Project(String projectId, String projectName, List<Node> nodes) {}
    record Detail(String title, List<String> nodes, String content, String artifactId) {}
    private static final String PROJECT = "{projectId}", REQUIREMENT = "{requirementId}";
    private static final HttpClient CLIENT = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3))
            .followRedirects(HttpClient.Redirect.NEVER).build();

    private static Denied bad() { return new Denied(502, "业务接口响应无效，请核对接口地址、业务编号和返回格式。"); }

    private final boolean mock;
    private final Set<String> plain = new HashSet<>();

    BusinessDirectory(Map<String,String> env) {
        mock = "1".equals(env.get("KUMO_MOCK"));
        for (var origin : env.getOrDefault("KUMO_SYSTEM_HTTP_ORIGINS", "").split(",")) {
            if (origin.isBlank()) continue;
            URI uri;
            try { uri = URI.create(origin.strip()); }
            catch (IllegalArgumentException malformed) { throw new IllegalArgumentException("Invalid business origin"); }
            if (!"http".equals(uri.getScheme()) || uri.getHost() == null || uri.getRawUserInfo() != null
                    || !uri.toString().equals("http://" + uri.getRawAuthority()) || uri.getPort() == 0 || uri.getPort() > 65535)
                throw new IllegalArgumentException("Expected an explicit HTTP business origin");
            plain.add(uri.toString());
        }
    }

    private URI endpoint(String url, String project, String requirement) {
        try {
            if (url == null || url.isBlank() || url.length() > 2048) throw new IllegalArgumentException();
            String resolved = url;
            if (project != null) {
                identifier(project);
                identifier(requirement);
                resolved = url.replace(PROJECT, project).replace(REQUIREMENT, requirement);
                if (!url.contains(PROJECT)) resolved += (resolved.contains("?") ? "&" : "?") + "projectId=" + project;
                if (!url.contains(REQUIREMENT)) resolved += (resolved.contains("?") ? "&" : "?") + "requirementId=" + requirement;
            }
            URI uri = URI.create(resolved);
            String authority = uri.getScheme() + "://" + uri.getRawAuthority();
            if (uri.getHost() == null || !url.startsWith(authority) || uri.getRawUserInfo() != null
                    || uri.getPort() == 0 || uri.getPort() > 65535 || uri.getRawFragment() != null
                    || Arrays.asList(uri.getRawPath().split("/")).contains("..") || !uri.getRawPath().equals(uri.normalize().getRawPath())
                    || uri.getRawPath().matches("(?i).*%(?:2e|2f|5c|25).*")
                    || !("https".equals(uri.getScheme()) || "http".equals(uri.getScheme())
                    && (plain.contains(authority) || mock && "127.0.0.1".equals(uri.getHost()) && uri.getPort() > 0)))
                throw new IllegalArgumentException();
            return uri;
        } catch (IllegalArgumentException malformed) {
            throw new Denied(400, "请填写有效的 HTTPS 接口地址，业务参数仅可用于路径或查询。");
        }
    }

    void validate(String directoryUrl, String detailUrl) {
        if (!directoryUrl.isEmpty()) endpoint(directoryUrl, null, null);
        if (!detailUrl.isEmpty()) endpoint(detailUrl, "project", "requirement");
    }

    private static JsonNode fetch(URI endpoint) {
        try {
            var request = HttpRequest.newBuilder(endpoint).timeout(Duration.ofSeconds(5))
                    .header("Accept", "application/json").GET().build();
            var future = CLIENT.sendAsync(request, info -> new BoundedBody());
            HttpResponse<byte[]> response;
            try { response = future.get(6, TimeUnit.SECONDS); }
            finally { if (!future.isDone()) future.cancel(true); }
            if (response.statusCode() != 200) throw bad();
            var text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(response.body()));
            var root = JSON.readTree(text.toString());
            if (root == null || !root.isObject()) throw bad();
            return root;
        } catch (InterruptedException cancelled) {
            Thread.currentThread().interrupt();
            throw bad();
        } catch (IOException | ExecutionException | CancellationException | TimeoutException failed) {
            throw new Denied(502, "无法读取业务接口，请检查服务和返回格式。");
        }
    }

    private static String id(JsonNode value) {
        if (!value.isTextual() || !value.textValue().matches("[A-Za-z0-9][A-Za-z0-9_.:-]{0,119}")) throw bad();
        return value.textValue();
    }

    private static String text(JsonNode value, int limit) {
        if (!value.isTextual() || value.textValue().length() > limit || value.textValue().isBlank()
                || !StandardCharsets.UTF_8.newEncoder().canEncode(value.textValue())) throw bad();
        return value.textValue();
    }

    List<Project> projects(String url) {
        var input = fetch(endpoint(url, null, null)).path("projects");
        if (!input.isArray()) throw bad();
        var projects = new ArrayList<Project>();
        var seen = new HashSet<String>();
        for (var item : input) {
            String project = id(item.path("projectId"));
            if (!seen.add(project) || !item.path("nodes").isArray()) throw bad();
            var nodes = new ArrayList<Node>();
            var names = new HashSet<String>();
            for (var node : item.path("nodes")) {
                String key = id(node.path("id"));
                if (!names.add(key)) throw bad();
                nodes.add(new Node(key, text(node.path("name"), 200)));
            }
            projects.add(new Project(project, text(item.path("projectName"), 200), List.copyOf(nodes)));
        }
        return List.copyOf(projects);
    }

    Detail detail(String url, String project, String requirement) {
        var root = fetch(endpoint(url, project, requirement));
        if (!project.equals(id(root.path("projectId"))) || !requirement.equals(id(root.path("requirementId")))) throw bad();
        var raw = root.path("nodes");
        if (!raw.isArray() || raw.size() > 16 || root.hasNonNull("content") && root.hasNonNull("artifactId")) throw bad();
        var nodes = new LinkedHashSet<String>();
        for (var node : raw) if (!nodes.add(id(node))) throw bad();
        return new Detail(root.hasNonNull("title") ? text(root.path("title"), 500) : requirement, List.copyOf(nodes),
                root.hasNonNull("content") ? text(root.path("content"), 64000) : "",
                root.hasNonNull("artifactId") ? id(root.path("artifactId")) : null);
    }

    List<Target> resolve(String url, App app, Request request, String nodeName) {
        String project = request.projectId();
        if (!app.owns(project)) throw new Denied(403, "项目未授权");
        if (request.node() != null) app.route(project, request.node());
        if (url.isEmpty()) {
            if (request.node() == null) throw new Denied(400, "未配置业务详情接口，请指定业务节点。");
            return List.of(new Target(request.node(), request.requirementId(), "", "", request.artifactId()));
        }
        var detail = detail(url, project, request.requirementId());
        if (request.artifactId() != null && !request.artifactId().equals(detail.artifactId()))
            throw new Denied(403, "交付物版本未获授权");
        if (request.node() != null && !detail.nodes().contains(request.node()))
            throw new Denied(409, "指定节点「" + nodeName + "」不在当前业务的可执行节点中。");
        var targets = new ArrayList<Target>();
        for (String node : detail.nodes()) {
            if (request.node() != null && !request.node().equals(node)) continue;
            if (app.routes().stream().noneMatch(r -> r.projectId().equals(project) && r.node().equals(node))) continue;
            targets.add(new Target(node, detail.title(), "", detail.content(), detail.artifactId()));
        }
        if (targets.isEmpty()) throw new Denied(409, "当前业务没有可执行的已绑定节点");
        return List.copyOf(targets);
    }

    private static final class BoundedBody implements HttpResponse.BodySubscriber<byte[]> {
        final HttpResponse.BodySubscriber<byte[]> sink = HttpResponse.BodySubscribers.ofByteArray();
        Flow.Subscription subscription;
        int remaining = 512 * 1024;
        public CompletionStage<byte[]> getBody() { return sink.getBody(); }
        public void onSubscribe(Flow.Subscription current) { subscription = current; sink.onSubscribe(current); }
        public void onComplete() { sink.onComplete(); }
        public void onError(Throwable failure) { sink.onError(failure); }
        public void onNext(List<ByteBuffer> buffers) {
            for (var buf : buffers) {
                if ((remaining -= buf.remaining()) < 0) {
                    subscription.cancel();
                    sink.onError(bad());
                    return;
                }
            }
            sink.onNext(buffers);
        }
    }
}
