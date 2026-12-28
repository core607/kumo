package kumo;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.*;
import java.nio.file.*;
import java.nio.file.attribute.*;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.regex.Pattern;

import static java.nio.charset.StandardCharsets.UTF_8;

/** One private, short-lived kubectl configuration per check or attempt. */
final class ClusterTarget implements AutoCloseable {
    private static final Pattern VERSION = Pattern.compile("v1\\.([0-9]{1,3})\\.[0-9]{1,5}([+.-][A-Za-z0-9.-]{1,64})?");
    private final List<String> command;
    private final String namespace;
    private final Path root;
    private final Path config;

    ClusterTarget(List<String> kubectl, KubeConfig kube, String context, boolean anonymous) throws IOException {
        namespace = kube.namespace(context);
        byte[] json = kube.isolated(context, anonymous);
        root = Files.createTempDirectory("kumo-cluster-");
        config = root.resolve("config");
        try {
            Files.createFile(config);
            boolean posix = config.getFileSystem().supportedFileAttributeViews().contains("posix");
            if (!posix) {
                var acl = Files.getFileAttributeView(config, AclFileAttributeView.class);
                if (acl == null) throw new IOException("Cannot restrict kubeconfig access");
                acl.setAcl(List.of(AclEntry.newBuilder().setPrincipal(acl.getOwner()).setType(AclEntryType.ALLOW)
                        .setPermissions(EnumSet.allOf(AclEntryPermission.class)).build()));
            }
            Files.write(config, json);
            if (posix) Files.setPosixFilePermissions(config, PosixFilePermissions.fromString("r--------"));
            else if (!config.toFile().setReadOnly()) throw new IOException("Cannot protect kubeconfig");
            var args = new ArrayList<>(kubectl);
            args.add("--kubeconfig=" + config);
            args.add("--cache-dir=" + root.resolve("cache"));
            command = List.copyOf(args);
        } catch (IOException | RuntimeException failure) {
            close();
            throw failure;
        } finally { Arrays.fill(json, (byte) 0); }
    }

    List<String> command() { return command; }
    String namespace() { return namespace; }
    Path config() { return config; }

    @Override public void close() throws IOException {
        if (Files.notExists(root)) return;
        if (Files.exists(config) && !config.getFileSystem().supportedFileAttributeViews().contains("posix"))
            Files.setAttribute(config, "dos:readonly", false, LinkOption.NOFOLLOW_LINKS);
        try (var paths = Files.walk(root)) {
            for (Path item : paths.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(item);
        }
    }

    private static final String AUTH = "集群拒绝认证或无权检查当前身份";
    private static final String UNKNOWN = "未能确认集群身份，请检查 API 支持和认证权限";
    private static final String UNAVAILABLE = "无法连接集群，请检查地址、网络及 kubectl";
    private static final class Failure extends Exception {
        Failure(String safe) { super(safe); }
    }

    static ClusterCatalog.Health probe(List<String> kubectl, KubeConfig kube, String context) {
        String version = "";
        try (var target = new ClusterTarget(kubectl, kube, context, false)) {
            String value = target.run(null, "get", "--raw=/version").path("gitVersion").asText();
            var match = VERSION.matcher(value);
            if (!match.matches()) throw new Failure("未能读取 Kubernetes 版本");
            version = value;
            if (Integer.parseInt(match.group(1)) >= 28) {
                var review = target.run("""
                        {"kind":"SelfSubjectReview","apiVersion":"authentication.k8s.io/v1"}
                        """, "create", "--raw=/apis/authentication.k8s.io/v1/selfsubjectreviews", "-f", "-");
                var info = review.at("/status/userInfo");
                String user = info.path("username").asText();
                if (user.isBlank() || user.equals("system:anonymous") || !authenticated(info.path("groups")))
                    throw new Failure(UNKNOWN);
            } else {
                // Older clusters lack v1 SelfSubjectReview. Require a protected endpoint and a negative control.
                target.reviewAccess();
                try (var anonymous = new ClusterTarget(kubectl, kube, context, true)) {
                    anonymous.reviewAccess();
                    throw new Failure(UNKNOWN);
                } catch (Failure failure) {
                    if (!AUTH.equals(failure.getMessage())) throw failure;
                }
            }
            return new ClusterCatalog.Health(true, Instant.now().toString(), version, "连接与认证检查通过");
        } catch (Failure failure) {
            return new ClusterCatalog.Health(false, Instant.now().toString(), version, failure.getMessage());
        } catch (IOException | RuntimeException failure) {
            return new ClusterCatalog.Health(false, Instant.now().toString(), version, UNAVAILABLE);
        }
    }

    private static boolean authenticated(JsonNode groups) {
        if (!groups.isArray()) return false;
        for (var group : groups) if ("system:authenticated".equals(group.textValue())) return true;
        return false;
    }

    private void reviewAccess() throws Failure {
        var review = run("""
                {"kind":"SelfSubjectAccessReview","apiVersion":"authorization.k8s.io/v1",
                 "spec":{"nonResourceAttributes":{"path":"/api","verb":"get"}}}
                """, "create", "--raw=/apis/authorization.k8s.io/v1/selfsubjectaccessreviews", "-f", "-");
        if (!review.at("/status/allowed").isBoolean() || !review.at("/status/allowed").asBoolean())
            throw new Failure(UNKNOWN);
    }

    private JsonNode run(String payload, String... args) throws Failure {
        var argv = new ArrayList<>(command);
        argv.add("--request-timeout=6s");
        argv.addAll(List.of(args));
        var builder = new ProcessBuilder(argv);
        var environment = builder.environment();
        environment.keySet().removeIf(k -> !Set.of("PATH", "SYSTEMROOT", "WINDIR", "TMP", "TEMP", "TMPDIR")
                .contains(k.toUpperCase(Locale.ROOT)));
        environment.put("HOME", root.toString());
        environment.put("USERPROFILE", root.toString());
        environment.put("KUBECTL_KUBERC", "false");
        Process process;
        try { process = builder.start(); }
        catch (IOException error) { throw new Failure(UNAVAILABLE); }
        var output = new FutureTask<>(() -> process.getInputStream().readNBytes(65537));
        var error = new FutureTask<>(() -> process.getErrorStream().readNBytes(65537));
        try {
            Thread.startVirtualThread(output);
            Thread.startVirtualThread(error);
            try (var input = process.getOutputStream()) {
                if (payload != null) input.write(payload.getBytes(UTF_8));
            }
            if (!process.waitFor(9, TimeUnit.SECONDS)) throw new Failure("集群连接超时");
            if (process.exitValue() != 0) {
                String reason = new String(error.get(1, TimeUnit.SECONDS), UTF_8).toLowerCase(Locale.ROOT);
                if (reason.contains("x509") || reason.contains("tls")) throw new Failure("TLS 证书验证失败");
                if (reason.contains("forbidden") || reason.contains("unauthorized") || reason.contains("logged in"))
                    throw new Failure(AUTH);
                throw new Failure(UNAVAILABLE);
            }
            byte[] response = output.get(1, TimeUnit.SECONDS);
            if (response.length > 65536) throw new Failure("集群响应过大");
            return Access.JSON.readTree(response);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new Failure("检查中断");
        } catch (ExecutionException | TimeoutException | IOException invalid) {
            throw new Failure(UNAVAILABLE);
        } finally {
            output.cancel(true);
            error.cancel(true);
            if (process.isAlive()) {
                process.descendants().forEach(ProcessHandle::destroyForcibly);
                process.destroyForcibly();
            }
        }
    }
}
