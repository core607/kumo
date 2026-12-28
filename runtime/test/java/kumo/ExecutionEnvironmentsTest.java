package kumo;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static kumo.ExecutionEnvironments.*;
import static org.junit.jupiter.api.Assertions.*;

class ExecutionEnvironmentsTest {
    private static final String PYTHON = System.getenv().getOrDefault("PYTHON",
            System.getProperty("os.name").startsWith("Windows") ? "python" : "python3");
    private static final Map<String,String> APPS = Map.of("sample", "Demo", "partner", "外部系统");
    private static final String ROUTE = "/execution-environments";
    private static final String CLI = """
            import sys, json
            from pathlib import Path
            root = Path(__file__).parent
            config, cache, ns, namespace, op, *args = sys.argv[1:]
            assert config.startswith('--kubeconfig=') and Path(config.split('=', 1)[1]).is_file()
            assert ns == '-n' and namespace == 'jobs'
            job, attached, deleted = (root / path for path in ('job', 'attached', 'deleted'))
            if op == 'create':
                obj = json.load(sys.stdin)
                if obj['kind'] == 'SelfSubjectAccessReview':
                    assert obj['spec']['resourceAttributes']['namespace'] == namespace
                    print(json.dumps({'status': {'allowed': not (root/'denied').exists()}}))
                elif '--dry-run=server' in args:
                    print(json.dumps(obj))
                else:
                    obj['metadata']['uid'] = 'job-uid'
                    job.write_text(json.dumps(obj))
                    attached.unlink(missing_ok=True)
                    deleted.unlink(missing_ok=True)
                    print(json.dumps(obj))
                sys.exit(0)
            obj = json.loads(job.read_text())
            if op == 'exec':
                attached.touch()
                req = json.load(sys.stdin)
                if 'kumoEnvironment' in req:
                    assert req['kumoEnvironment'] == {'KUMO_MODEL_KEY':'fixture-key'}
                    req = req['attempt']
                result = {k:req[k] for k in ('protocol','runId','attemptId','inputVersion')}
                result.update(type='result',output=json.dumps(dict(python='3.12.1',sdk='0.3.314',cli='2.191.3')))
                print(json.dumps(result))
            elif op == 'delete':
                if (root/'blocked').exists(): sys.exit(2)
                deleted.touch()
            elif args[0] == 'jobs':
                print(json.dumps(dict(items=[] if deleted.exists() else [obj])))
            elif args[0] == 'job':
                print(json.dumps(dict(metadata=obj['metadata'], status=dict(succeeded=1,conditions=[dict(type='Complete',status='True')]))))
            else:
                ref = dict(kind='Job', controller=True, uid='job-uid')
                status = dict(phase='Succeeded' if attached.exists() else 'Running',
                              containerStatuses=[dict(name='worker',state=dict(terminated=dict(exitCode=0)))],
                              conditions=[dict(type='Ready', status='True')])
                pod = dict(metadata=dict(name='test-pod',uid='pod-uid',ownerReferences=[ref]),status=status,
                           spec=obj['spec']['template']['spec'])
                print(json.dumps(dict(items=[] if deleted.exists() else [pod])))
            """;
    @TempDir Path data;
    private ExecutionEnvironments environments;
    private ClusterCatalog clusters;

    @BeforeEach void setup() throws Exception {
        var mount = Files.createDirectory(data.resolve("mount"));
        Files.writeString(mount.resolve("namespace"), "server");
        Files.writeString(mount.resolve("ca.crt"), "fixture");
        Files.writeString(mount.resolve("token"), "fixture-token");
        var script = Files.writeString(data.resolve("kubectl.py"), CLI);
        clusters = new ClusterCatalog(data, new CredentialStore(data, Map.of()), mount,
                Map.of("KUBERNETES_SERVICE_HOST", "192.0.2.1"), List.of(PYTHON, "-I", "-B", script.toString()));
        reload();
    }

    private void reload() throws Exception {
        environments = new ExecutionEnvironments(data, clusters, Execution.offline(), PYTHON, 2, "builtin:test");
    }
    private ObjectNode initial() { return Access.JSON.valueToTree(environments.list().getFirst()); }
    private ObjectNode job() {
        return initial().put("id", "").put("version", 0).put("name", "远端").put("location", "kubernetes")
                .put("clusterId", "in-cluster").put("namespace", "jobs").put("pullSecret", "registry-example")
                .put("cpuMillis", 750).put("memoryMiB", 384).put("timeoutSeconds", 60);
    }
    private Spec save(ObjectNode form) throws Exception {
        return ((View) environments.handle(ROUTE, form, APPS, List.of())).environment();
    }
    private EnvironmentCheck.Report test(Spec spec) throws Exception {
        return (EnvironmentCheck.Report) environments.handle(ROUTE + "/test",
                Access.JSON.valueToTree(Map.of("id", spec.id(), "version", spec.version())), APPS, List.of());
    }
    private JsonNode list() throws Exception {
        return Access.JSON.valueToTree(environments.handle(ROUTE, null, APPS, List.of()));
    }

    @Test void fixedAllocationsBlockWithoutBorrowingAndWakeOnRelease() throws Exception {
        assertEquals("default", list().at("/environments/0/id").asText());
        assertFalse(environments.available("default", "partner"));
        var form = initial();
        form.putObject("allocations").put("sample", 1).put("partner", 1);
        Spec spec = save(form);
        assertThrows(Registry.Conflict.class, () -> save(form));
        var pin = environments.pin("default", "sample");
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = environments.acquire(pin, "sample");
            var waiting = pool.submit(() -> environments.acquire(pin, "sample"));
            try (var partner = environments.acquire(environments.pin("default", "partner"), "partner")) {
                assertThrows(Registry.Conflict.class, () -> test(spec));
                assertThrows(Registry.Conflict.class, () -> save(initial().set("allocations", Access.JSON.createObjectNode())));
            }
            assertThrows(TimeoutException.class, () -> waiting.get(150, TimeUnit.MILLISECONDS));
            first.pending();
            first.close();
            assertEquals(1, list().at("/environments/0/used/sample").asInt());
            first.recovered();
            try (var second = waiting.get(3, TimeUnit.SECONDS)) {
                first.close();
                assertEquals(1, list().at("/environments/0/used/sample").asInt());
            }
        }
        assertTrue(list().at("/environments/0/used").isEmpty());
        assertThrows(IllegalArgumentException.class, () -> save(initial().put("capacity", 1)));
        assertThrows(IllegalArgumentException.class, () -> save(job().put("cpuMillis", 0.5)));
        assertThrows(IllegalArgumentException.class, () -> save(job().put("pullSecret", "../file")));
    }

    @Test void customEngineUsesPinnedPlacementWithoutWritingRuntimeCredentialsToManifest() throws Exception {
        assertThrows(IllegalArgumentException.class, () -> new Pin("missing", 1, "kubernetes", null, "jobs", "", 1, 1, 1));
        Spec remote = save(job());
        var pin = environments.pin(remote.id(), "sample");
        ObjectNode form = Access.JSON.valueToTree(remote);
        save(form.put("namespace", "changed").put("enabled", false));
        reload();
        assertFalse(environments.available(remote.id(), "sample"));
        var run = environments.launch(pin, "custom", "example/custom:v1", Map.of("KUMO_MODEL_KEY", "fixture-key"), null);
        var outcome = run.run(new Attempt(1, "run", "attempt", "custom", "invoke", 0, "payload", null, null, List.of()), s -> {});
        assertEquals("succeeded", outcome.status());
        String manifest = Files.readString(data.resolve("job"));
        assertFalse(manifest.contains("fixture-key") || manifest.contains("payload") || manifest.contains("fixture-token"));
        var pod = Access.JSON.readTree(manifest).at("/spec/template/spec");
        assertEquals("example/custom:v1", pod.at("/containers/0/image").asText());
        assertEquals("750m", pod.at("/containers/0/resources/requests/cpu").asText());
        assertEquals("384Mi", pod.at("/containers/0/resources/limits/memory").asText());
        assertEquals("registry-example", pod.at("/imagePullSecrets/0/name").asText());
        environments.recover(pin, "custom", "example/custom:v1", "run", "attempt");
        assertTrue(Files.exists(data.resolve("deleted")));
    }

    @Test void probeChecksPermissionsAndConfirmsCleanupEvenAfterRestart() throws Exception {
        Spec remote = save(job());
        Files.createFile(data.resolve("denied"));
        assertEquals("命名空间与权限", test(remote).stage());
        assertTrue(Files.notExists(data.resolve("job")));
        Files.delete(data.resolve("denied"));
        Files.createFile(data.resolve("blocked"));
        assertFalse(test(remote).cleanupConfirmed());
        reload();
        assertEquals(1, list().at("/environments/1/testing").asInt());
        Files.delete(data.resolve("blocked"));
        assertTrue(test(remote).success());
        assertEquals(0, list().at("/environments/1/testing").asInt());
        assertTrue(Files.exists(data.resolve("deleted")));
        assertTrue(Files.readString(data.resolve("job")).contains("builtin:test"));
    }

    @Test void localProbeReportsInstalledCapabilitiesAndReturnsItsSlot() throws Exception {
        var result = test(environments.list().getFirst());
        for (var step : result.checks()) if (List.of("Python", "通信回传", "资源清理").contains(step.name()))
            assertEquals("passed", step.status(), step.name());
        assertEquals(result.success(), result.checks().stream().allMatch(c -> c.status().equals("passed")));
        assertEquals(0, list().at("/environments/0/testing").asInt());
    }
}
