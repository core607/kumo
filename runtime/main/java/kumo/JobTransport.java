package kumo;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;

/** One pinned image and namespace. Runtime credentials travel over the attached stream only. */
final class JobTransport implements Execution.Transport {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String DISPATCH = "kumo.local/dispatch";
    private static final String APP = "kumo-worker";
    private static final String SCOPE = "app=" + APP + ",kumo.local/instance=demo," + DISPATCH;
    private static final String ROOT = "/opt/kumo/worker";
    private final String provider, image, namespace;
    private final int timeoutSeconds;
    private final Semaphore slots;
    private final List<String> prefix;
    private final Resources resources;
    private final Map<String, String> workerEnv;
    private final Map<String, String> controlEnv;
    private final Consumer<String> check;
    record Resources(int cpuMillis, int memoryMiB, String pullSecret) {
        Resources {
            if (cpuMillis < 1 || cpuMillis > 64000 || memoryMiB < 1 || memoryMiB > 262144 ||
                    pullSecret == null || pullSecret.length() > 253 ||
                    !pullSecret.isEmpty() && !pullSecret.matches("[a-z0-9](?:[-a-z0-9]*[a-z0-9])?(?:[.][a-z0-9](?:[-a-z0-9]*[a-z0-9])?)*"))
                throw new IllegalArgumentException("请检查 CPU、内存和镜像拉取凭证名称");
        }
    }

    JobTransport(String provider, String image, int timeoutSeconds, int maxJobs) throws IOException {
        this(provider, image, timeoutSeconds, maxJobs, namespace(), List.of("kubectl", "--cache-dir=/tmp/kumo-kubectl"));
    }

    private static String namespace() throws IOException {
        if (System.getenv("KUBECONFIG") != null) throw new IOException("Job mode requires in-cluster credentials");
        return Files.readString(Path.of("/var/run/secrets/kubernetes.io/serviceaccount/namespace")).strip();
    }

    JobTransport(String provider, String image, int timeoutSeconds, int maxJobs, String namespace, List<String> executable) {
        this(provider, image, timeoutSeconds, maxJobs, namespace, executable, null, Map.of(), null);
    }

    JobTransport(String provider, String image, int timeoutSeconds, int maxJobs, String namespace, List<String> executable,
                 Resources resources, Map<String, String> workerEnv, Consumer<String> check) {
        if (maxJobs < 1 || maxJobs > 16) throw new IllegalArgumentException("KUMO_MAX_JOBS must be between 1 and 16");
        if (timeoutSeconds < 1
                || !namespace.matches("[a-z0-9](?:[-a-z0-9]{0,61}[a-z0-9])?")
                || image == null || image.length() > 512 || !image.matches(
                "(?:[a-z0-9.-]+(?::[0-9]{1,5})?/)?(?:[a-z0-9][a-z0-9._-]*/)*[a-z0-9][a-z0-9._-]*"
                + "(?::[a-zA-Z0-9_][a-zA-Z0-9._-]{0,127})?(?:@sha256:[a-f0-9]{64})?")) {
            throw new IllegalArgumentException("Invalid Job configuration");
        }
        this.provider = provider;
        this.image = image;
        this.namespace = namespace;
        this.timeoutSeconds = timeoutSeconds;
        this.slots = new Semaphore(maxJobs, true);
        this.workerEnv = BuiltinHarness.settings(provider, workerEnv);
        this.resources = resources;
        this.check = check;
        var client = new HashMap<String, String>();
        for (String key : List.of("PATH", "SystemRoot", "WINDIR", "TMP", "TEMP", "TMPDIR"))
            if (System.getenv(key) != null) client.put(key, System.getenv(key));
        client.put("KUBECTL_KUBERC", "false");
        if (resources == null)
            for (String key : List.of("KUBERNETES_SERVICE_HOST", "KUBERNETES_SERVICE_PORT", "KUBERNETES_SERVICE_PORT_HTTPS"))
                if (System.getenv(key) != null) client.put(key, System.getenv(key));
        this.controlEnv = Map.copyOf(client);
        var command = new ArrayList<>(executable);
        command.addAll(List.of("-n", namespace));
        prefix = List.copyOf(command);
    }

    int timeoutSeconds() { return timeoutSeconds; }

    private byte[] manifest(String name, String dispatch, int seconds) throws IOException {
        var labels = Map.of(DISPATCH, dispatch, "app", APP, "kumo.local/instance", "demo", "kumo.local/job", name);
        var env = BuiltinHarness.podEnvironment(provider, resources != null, check != null, seconds);
        var custom = resources == null ? Map.of() : Map.of("cpu", resources.cpuMillis + "m", "memory", resources.memoryMiB + "Mi");
        var worker = Map.of(
                "name", "worker", "image", image, "imagePullPolicy", "IfNotPresent", "workingDir", ROOT, "env", env,
                "resources", resources == null ? Map.of("requests", Map.of("cpu", "500m", "memory", "1Gi"),
                        "limits", Map.of("cpu", "1", "memory", "2Gi")) : Map.of("requests", custom, "limits", custom),
                "securityContext", Map.of("readOnlyRootFilesystem", true, "allowPrivilegeEscalation", false,
                        "capabilities", Map.of("drop", List.of("ALL"))),
                "volumeMounts", List.of(Map.of("name", "scratch", "mountPath", "/tmp")));
        var pod = new HashMap<String,Object>(Map.of("serviceAccountName", APP, "automountServiceAccountToken", false,
                "nodeSelector", Map.of("kubernetes.io/os", "linux", "kubernetes.io/arch", "amd64"),
                "restartPolicy", "Never", "enableServiceLinks", false, "terminationGracePeriodSeconds", 5,
                "securityContext", Map.of("runAsNonRoot", true, "runAsUser", 10001, "runAsGroup", 10001,
                        "fsGroup", 10001, "seccompProfile", Map.of("type", "RuntimeDefault")),
                "containers", List.of(worker),
                "volumes", List.of(Map.of("name", "scratch", "emptyDir", Map.of("sizeLimit", "512Mi")))));
        if (resources != null && !resources.pullSecret.isEmpty())
            pod.put("imagePullSecrets", List.of(Map.of("name", resources.pullSecret)));
        return JSON.writeValueAsBytes(Map.of("apiVersion", "batch/v1", "kind", "Job",
                "metadata", Map.of("name", name, "namespace", namespace, "labels", labels),
                "spec", Map.of("backoffLimit", 0, "activeDeadlineSeconds", seconds, "ttlSecondsAfterFinished", 300,
                        "template", Map.of("metadata", Map.of("labels", labels), "spec", pod))));
    }

    private static String name(String runId, String attemptId) throws IOException {
        return "kumo-" + UUID.nameUUIDFromBytes(JSON.writeValueAsBytes(List.of(runId, attemptId)));
    }

    @Override
    public long send(Attempt input, Attempt.Events events) throws IOException, InterruptedException {
        // All cases share this controller. Waiting is interruptible and costs no Job time.
        slots.acquire();
        try {
            return dispatch(input, events);
        } finally {
            slots.release();
        }
    }

    private long dispatch(Attempt input, Attempt.Events events) throws IOException, InterruptedException {
        if (Thread.interrupted()) throw new InterruptedException();
        String job = name(input.runId(), input.attemptId());
        String dispatch = UUID.randomUUID().toString();
        int seconds = input.timeoutSeconds() > 0 ? Math.min(input.timeoutSeconds(), timeoutSeconds) : timeoutSeconds;
        long deadline = System.nanoTime() + Duration.ofSeconds(seconds).toNanos();
        byte[] payload = workerEnv.isEmpty() ? input.encode() :
                JSON.writeValueAsBytes(Map.of("kumoEnvironment", workerEnv, "attempt", input));
        if (payload.length >= (1 << 20)) throw new IOException("Attempt exceeds transport limit");
        byte[] spec = manifest(job, dispatch, seconds);
        if (check != null) {
            check.accept("permissions");
            preflight(deadline, spec);
            check.accept("scheduling");
        }
        String stage = "create";
        String uid = null;
        try {
            var created = control(deadline, spec, "create", "-f", "-", "-o", "json");
            uid = created.at("/metadata/uid").asText();
            require(!uid.isBlank() && job.equals(created.at("/metadata/name").asText())
                    && dispatch.equals(created.at("/metadata/labels").path(DISPATCH).asText()));
            events.jobCreated(job, uid);
            stage = "ready";
            if (check != null) check.accept("startup");
            var pod = awaitPod(dispatch, uid, null, deadline);
            String podName = pod.at("/metadata/name").asText();
            String podUid = pod.at("/metadata/uid").asText();
            require(podName.matches("[a-z0-9][a-z0-9.-]+") && !podUid.isBlank());
            events.podReady(podName, podUid);
            System.out.printf("Job %s uid=%s Pod %s uid=%s ready%n", job, uid, podName, podUid);
            stage = "attach";
            if (check != null) check.accept("exchange");
            // Suppress the local kubectl PID and hold the terminal event until the Job is confirmed.
            var stream = new Attempt.Events(input, value -> {
                try {
                    events.accept(input.event("progress", "stage", value));
                } catch (IOException failure) {
                    throw new UncheckedIOException(failure);
                }
            }, ignored -> {});
            var attach = argv("exec", "-i", podName, "-c", "worker", "--",
                    "python", "-I", "-u", "-B", ROOT + "/channel.py", "attach");
            new ProcessTransport(attach, Duration.ofNanos(remaining(deadline)), null, controlEnv).send(input, stream, payload);
            var result = stream.terminal();
            stage = "pod-exit";
            awaitPod(dispatch, uid, podUid, deadline);
            stage = "job-complete";
            while (true) {
                var status = control(deadline, null, "get", "job", job, "-o", "json");
                require(uid.equals(status.at("/metadata/uid").asText()) && status.at("/status/failed").asInt() == 0);
                if (condition(status, "Complete") && status.at("/status/succeeded").asInt() == 1) break;
                Thread.sleep(1000);
            }
            remaining(deadline);
            if (check != null) {
                check.accept("cleanup");
                stage = "cleanup";
                clean(job, dispatch);
            }
            events.accept(JSON.writeValueAsBytes(result));
            System.out.printf("Job %s uid=%s Pod uid=%s exit=0 terminal=%s%n", job, uid, podUid, result.path("type").asText());
            return 0;
        } catch (IOException | InterruptedException | RuntimeException failure) {
            System.out.printf("Job %s interrupted=%s stage=%s%n", job, failure instanceof InterruptedException, stage);
            if ("create".equals(stage) && failure instanceof Execution.Unavailable) throw failure;
            if ("cleanup".equals(stage)) throw new Execution.CleanupPending();
            boolean interrupted = Thread.interrupted();
            boolean expired = failure instanceof Execution.Deadline;
            // A cluster may shorten the Job deadline independently of the controller.
            if (!expired && !interrupted && !(failure instanceof InterruptedException)
                    && !(failure instanceof Execution.CleanupPending) && uid != null) {
                try {
                    expired = deadlineExceeded(job, uid, seconds);
                } catch (InterruptedException cancelled) { interrupted = true; }
                catch (IOException | RuntimeException ignored) { /* Still clean up without inferring a cause. */ }
            }
            try {
                clean(job, dispatch);
            } catch (IOException | InterruptedException | RuntimeException cleanup) {
                interrupted |= cleanup instanceof InterruptedException;
                System.err.printf("Job %s cleanup unconfirmed; deadline and TTL remain in effect%n", job);
                throw new Execution.CleanupPending();
            } finally {
                if (interrupted) Thread.currentThread().interrupt();
            }
            if (expired) throw new Execution.Deadline();
            throw failure;
        }
    }

    private void preflight(long deadline, byte[] spec) throws IOException, InterruptedException {
        for (String resource : List.of("jobs", "pods", "pods/exec")) {
            var verbs = resource.equals("pods") ? List.of("get", "list") : resource.equals("jobs") ?
                    List.of("get", "list", "delete") : List.of("get", "create");
            for (String verb : verbs) {
                var attrs = new HashMap<>(Map.of("namespace", namespace, "verb", verb,
                        "resource", resource.split("/")[0], "group", resource.equals("jobs") ? "batch" : ""));
                if (resource.equals("pods/exec")) attrs.put("subresource", "exec");
                var review = JSON.writeValueAsBytes(Map.of("apiVersion", "authorization.k8s.io/v1",
                        "kind", "SelfSubjectAccessReview", "spec", Map.of("resourceAttributes", attrs)));
                require(control(deadline, review, "create", "--raw=/apis/authorization.k8s.io/v1/selfsubjectaccessreviews",
                        "-f", "-").at("/status/allowed").asBoolean());
            }
        }
        var planned = control(deadline, spec, "create", "--dry-run=server", "-f", "-", "-o", "json");
        require(namespace.equals(planned.at("/metadata/namespace").asText()));
    }

    private boolean deadlineExceeded(String job, String uid, int requested) throws IOException, InterruptedException {
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        do {
            var status = control(until, null, "get", "job", job, "-o", "json");
            if (!uid.equals(status.at("/metadata/uid").asText())) return false;
            for (var c : status.at("/status/conditions")) {
                if ("Failed".equals(c.path("type").asText()) && "True".equals(c.path("status").asText()))
                    return "DeadlineExceeded".equals(c.path("reason").asText());
            }
            // With a shortened deadline Pod removal can race the Job controller's status update.
            if (status.at("/spec/activeDeadlineSeconds").asInt(requested) >= requested) return false;
            Thread.sleep(150);
        } while (System.nanoTime() < until);
        return false;
    }

    private JsonNode awaitPod(String dispatch, String jobUid, String expectedUid, long deadline)
            throws IOException, InterruptedException {
        while (true) {
            var pods = control(deadline, null, "get", "pods", "-l", selector(dispatch), "-o", "json").path("items");
            require(pods.isArray() && pods.size() <= 1);
            if (!pods.isEmpty()) {
                var pod = pods.get(0);
                boolean owned = false;
                for (var ref : pod.at("/metadata/ownerReferences")) {
                    if (ref.path("controller").asBoolean() && "Job".equals(ref.path("kind").asText())
                            && jobUid.equals(ref.path("uid").asText())) owned = true;
                }
                require(owned && image.equals(pod.at("/spec/containers/0/image").asText())
                        && "worker".equals(pod.at("/spec/containers/0/name").asText()));
                String phase = pod.at("/status/phase").asText();
                require(!phase.equals("Failed"));
                if (expectedUid == null) {
                    require(!phase.equals("Succeeded"));
                    if (phase.equals("Running") && condition(pod, "Ready")) return pod;
                } else {
                    require(expectedUid.equals(pod.at("/metadata/uid").asText()));
                    if (phase.equals("Succeeded")) {
                        for (var status : pod.at("/status/containerStatuses")) {
                            if ("worker".equals(status.path("name").asText())
                                    && status.at("/state/terminated/exitCode").asInt(-1) == 0) return pod;
                        }
                        throw new IOException("No confirmed worker exit");
                    }
                }
            } else if (expectedUid != null) throw new IOException("Worker disappeared");
            Thread.sleep(1000);
        }
    }

    private static String selector(String dispatch) {
        return SCOPE + "=" + dispatch;
    }

    /** Recover only the interrupted attempt from this server's durable snapshot. */
    void recover(String runId, String attemptId) throws IOException, InterruptedException {
        if (runId == null || attemptId == null || attemptId.isBlank()) return;
        String job = name(runId, attemptId);
        var matches = control(System.nanoTime() + TimeUnit.SECONDS.toNanos(15), null, "get", "jobs",
                "--field-selector=metadata.name=" + job, "-l", SCOPE, "-o", "json").path("items");
        require(matches.isArray() && matches.size() <= 1);
        if (matches.isEmpty()) {
            if (resources != null) {
                var pods = control(System.nanoTime() + TimeUnit.SECONDS.toNanos(15), null, "get", "pods",
                        "-l", SCOPE + ",kumo.local/job=" + job, "-o", "json").path("items");
                if (!pods.isArray() || !pods.isEmpty()) throw new Execution.CleanupPending();
            }
            return;
        }
        var found = matches.get(0);
        String dispatch = found.at("/metadata/labels").path(DISPATCH).asText();
        require(job.equals(found.at("/metadata/name").asText()) && dispatch.matches("[0-9a-f-]{36}"));
        clean(job, dispatch);
    }

    private void clean(String job, String dispatch) throws IOException, InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(25);
        var name = "--field-selector=metadata.name=" + job;
        var filter = selector(dispatch);
        control(deadline, null, "delete", "jobs", "-l", filter, name, "--cascade=foreground",
                "--wait=false", "--ignore-not-found=true", "-o", "name");
        while (true) {
            var jobs = control(deadline, null, "get", "jobs", name, "-l", filter, "-o", "json").path("items");
            var pods = control(deadline, null, "get", "pods", "-l", filter, "-o", "json").path("items");
            require(jobs.isArray() && pods.isArray());
            if (jobs.isEmpty() && pods.isEmpty()) return;
            Thread.sleep(1000);
        }
    }

    private static void require(boolean valid) throws IOException {
        if (!valid) throw new IOException("Unexpected Job or Pod state");
    }

    private static boolean condition(JsonNode resource, String name) {
        for (var item : resource.at("/status/conditions")) {
            if (name.equals(item.path("type").asText()) && "True".equals(item.path("status").asText())) return true;
        }
        return false;
    }

    private static long remaining(long deadline) throws IOException {
        long left = deadline - System.nanoTime();
        if (left <= 0) throw new Execution.Deadline();
        return left;
    }

    private List<String> argv(String... args) {
        var command = new ArrayList<>(prefix);
        command.addAll(List.of(args));
        return command;
    }

    private JsonNode control(long deadline, byte[] payload, String... args) throws IOException, InterruptedException {
        if (Thread.interrupted()) throw new InterruptedException();
        long timeout = Math.min(remaining(deadline), TimeUnit.SECONDS.toNanos(25));
        var builder = new ProcessBuilder(argv(args)).redirectError(ProcessBuilder.Redirect.DISCARD);
        builder.environment().clear();
        builder.environment().putAll(controlEnv);
        ProcessTransport.removeServerCredentials(builder);
        Process child;
        try { child = builder.start(); }
        catch (IOException failed) { throw new Execution.Unavailable(); }
        var io = new FutureTask<byte[]>(() -> {
            try (var input = child.getOutputStream()) {
                if (payload != null) input.write(payload);
            }
            try (var output = child.getInputStream()) {
                byte[] data = output.readNBytes((1 << 20) + 1);
                require(data.length <= (1 << 20) && child.waitFor() == 0);
                return data;
            }
        });
        try {
            Thread.ofPlatform().daemon().start(io);
            byte[] data = io.get(timeout, TimeUnit.NANOSECONDS);
            return args[0].equals("delete") ? JSON.createObjectNode() : JSON.readTree(data);
        } catch (ExecutionException | TimeoutException failure) {
            if (failure instanceof TimeoutException && deadline - System.nanoTime() <= 0) throw new Execution.Deadline();
            throw new IOException("Control command unavailable");
        } finally {
            io.cancel(true);
            if (child.isAlive()) {
                child.descendants().forEach(ProcessHandle::destroyForcibly);
                child.destroyForcibly();
            }
        }
    }
}
