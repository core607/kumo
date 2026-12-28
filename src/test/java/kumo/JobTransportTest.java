package kumo;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(60)
class JobTransportTest {
    private static final String PYTHON = System.getenv().getOrDefault("PYTHON",
            System.getProperty("os.name").startsWith("Windows") ? "python" : "python3");
    private static final String IMAGE = "registry.example:5000/kumo/worker:trial";
    private static final Attempt INPUT = new Attempt(1, "run", "attempt", "analyst", "draft", 0,
            "synthetic-input\n“测试”", null, null, List.of());

    /** Emulates the control plane. Only the successful probe launches the real channel and Worker. */
    private static final String STUB = """
            import json, os, socket, subprocess, sys, time
            from pathlib import Path
            root = Path(__file__).parent
            mode, ns, namespace, op, *args = sys.argv[1:]
            assert (ns, namespace) == ('-n', 'test-lab')
            if mode == 'gate':
                if op == 'create':
                    (root / json.load(sys.stdin)['metadata']['name']).touch()
                    while not (root / 'release').exists():
                        time.sleep(0.05)
                    sys.exit(1)
                assert op in ('get', 'delete')
                print(json.dumps(dict(items=[])))
                sys.exit(0)
            manifest, attached, deleted = (root / n for n in ('job', 'attached', 'deleted'))
            if op == 'create':
                job = json.load(sys.stdin)
                job['metadata']['uid'] = 'job-uid'
                manifest.write_text(json.dumps(job))
                print(json.dumps(job))
                sys.exit(0)
            job = json.loads(manifest.read_text())
            meta = job['metadata']
            selector = 'app=kumo-worker,kumo.local/instance=demo,kumo.local/dispatch'
            own = selector + '=' + meta['labels']['kumo.local/dispatch']
            field = '--field-selector=metadata.name=' + meta['name']
            if op == 'delete':
                assert args[:4] == ['jobs', '-l', own, field]
                if mode == 'unavailable':
                    sys.exit(1)
                deleted.touch()
            elif op == 'exec':
                assert args == ['-i', 'kumo-pod', '-c', 'worker', '--', 'python', '-I', '-u', '-B',
                                '/opt/kumo/worker/channel.py', 'attach']
                attached.touch()
                if mode in ('hold', 'unavailable'):
                    time.sleep(40)
                if mode == 'ok':
                    with socket.socket() as s:
                        s.bind(('127.0.0.1', 0))
                        port = s.getsockname()[1]
                    env = {k: os.environ[k] for k in ('SYSTEMROOT','WINDIR','PATH') if k in os.environ}
                    env.update(KUMO_PROVIDER='python-probe', KUMO_CHANNEL_PORT=str(port), TMPDIR=str(root),
                               TEMP=str(root), TMP=str(root))
                    cmd = [sys.executable, '-I', '-u', '-B', str(Path('worker/channel.py').resolve())]
                    server = subprocess.Popen(cmd, stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, env=env)
                    try:
                        subprocess.run([*cmd, 'attach'], check=True, timeout=15, env=env)
                        assert server.wait(8) == 0
                    finally:
                        if server.poll() is None:
                            server.kill()
                            server.wait()
                else:
                    req = json.load(sys.stdin)
                    ids = {key: req[key] for key in ('protocol', 'runId', 'attemptId', 'inputVersion')}
                    result = json.dumps(dict(ids, type='result', output='unconfirmed'))
                    print(result)
                    if mode == 'double':
                        print(result)
            elif op == 'get' and args[0] == 'jobs':
                assert args[2] == '-l' and args[3] in (own, selector)
                print(json.dumps(dict(items=[job] if not deleted.exists() and field in args else [])))
            elif op == 'get' and args[0] == 'pods':
                assert args[1:3] == ['-l', own]
                ref = dict(kind='Job', controller=True, uid='wrong' if mode=='owner' else 'job-uid')
                pod = dict(metadata=dict(name='kumo-pod', uid='pod-uid', ownerReferences=[ref]),
                           spec=job['spec']['template']['spec'])
                state = dict(terminated=dict(exitCode=1 if mode == 'exit' else 0))
                pod['status'] = dict(phase='Succeeded' if attached.exists() else 'Running',
                                     containerStatuses=[dict(name='worker', state=state)],
                                     conditions=[dict(type='Ready', status='True')])
                print(json.dumps(dict(items=[] if deleted.exists() else [pod])))
            elif op == 'get' and args[:2] == ['job',meta['name']]:
                job['status'] = dict(succeeded=1, failed=int(mode=='job'),
                                     conditions=[dict(type='Complete', status='True')])
                if mode == 'deadline':
                    job['status'] = dict(failed=1, conditions=[dict(type='Failed', status='True', reason='DeadlineExceeded')])
                print(json.dumps(job))
            else:
                sys.exit(2)
            """;

    private static JobTransport transport(Path dir, String mode, int timeout) throws Exception {
        var script = Files.writeString(dir.resolve("stub.py"), STUB);
        var argv = List.of(PYTHON, "-I", "-B", script.toString(), mode);
        boolean model = mode.equals("secret");
        return new JobTransport(model ? "codebuddy" : "python-probe",
                model ? "example/worker@sha256:" + "a".repeat(64) : IMAGE, timeout, 2, "test-lab", argv);
    }

    private static Execution execution(Path dir, String mode, int timeout) throws Exception {
        return new Execution("kubernetes", "python-probe", transport(dir, mode, timeout));
    }

    @Test
    void onlyNamedProvidersAndValidImages() {
        for (String bad : List.of("", "--flag", "abc@sha256:a", "x y", "registry/image:")) {
            assertThrows(IllegalArgumentException.class, () -> new JobTransport("python-probe", bad, 30, 2, "ns", List.of()));
        }
        assertThrows(IllegalArgumentException.class, () -> new JobTransport("offline", IMAGE, 30, 2, "ns", List.of()));
        for (int limit : List.of(0, 17)) {
            assertThrows(IllegalArgumentException.class, () -> new JobTransport("python-probe", IMAGE, 30, limit, "ns", List.of()));
        }
        for (int limit : List.of(1, 16)) {
            assertDoesNotThrow(() -> new JobTransport("python-probe", IMAGE, 30, limit, "ns", List.of()));
        }
    }

    private static Execution.Outcome run(Execution execution, String id) {
        var input = new Attempt(1, id, id, "analyst", "draft", 0, "fixture", null, null, List.of());
        return execution.run(input, stage -> {});
    }

    private static long creates(Path root) throws Exception {
        try (var files = Files.list(root)) {
            return files.filter(file -> file.getFileName().toString().startsWith("kumo-")).count();
        }
    }

    @Test
    void sharedSlotsAndInterruptibleQueue(@TempDir Path dir) throws Exception {
        var shared = execution(dir, "gate", 40);
        try (var cases = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = cases.submit(() -> run(shared, "first"));
            var second = cases.submit(() -> run(shared, "second"));
            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
            while (creates(dir) < 2 && System.nanoTime() < until) Thread.sleep(30);
            assertEquals(2, creates(dir));
            var waiting = new FutureTask<>(() -> run(shared, "waiting"));
            Thread waiter = Thread.startVirtualThread(waiting);
            try {
                assertThrows(TimeoutException.class, () -> waiting.get(500, TimeUnit.MILLISECONDS));
            } finally {
                waiter.interrupt();
            }
            assertEquals("cancelled", waiting.get(5, TimeUnit.SECONDS).status());
            assertEquals(2, creates(dir));
            var next = cases.submit(() -> run(shared, "next"));
            assertThrows(TimeoutException.class, () -> next.get(500, TimeUnit.MILLISECONDS));
            assertEquals(2, creates(dir));
            first.cancel(true);
            while (creates(dir) < 3 && System.nanoTime() < until) Thread.sleep(30);
            assertEquals(3, creates(dir));
            Files.createFile(dir.resolve("release"));
            assertEquals("failed", second.get(10, TimeUnit.SECONDS).status());
            assertEquals("failed", next.get(10, TimeUnit.SECONDS).status());
            assertEquals("failed", cases.submit(() -> run(shared, "later")).get(10, TimeUnit.SECONDS).status());
            assertEquals(4, creates(dir));
        }
    }

    @Test
    void probeThroughRealChannel(@TempDir Path dir) throws Exception {
        var stages = new ArrayList<String>();
        var outcome = execution(dir, "ok", 40).run(INPUT, stages::add, pid -> fail("Local PID leaked"));
        assertEquals("succeeded", outcome.status());
        assertEquals(0, outcome.pid());
        assertEquals("测试初稿 · " + INPUT.instruction(), outcome.output());
        assertEquals(List.of("started", "working"), stages);
        String manifest = Files.readString(dir.resolve("job"));
        assertFalse(manifest.contains("synthetic-input") || manifest.contains("kumo-model"));
        var observed = outcome.dispatch();
        var job = new ObjectMapper().readTree(manifest).path("metadata");
        assertEquals(job.get("name").asText(), observed.jobName());
        assertEquals(job.get("uid").asText(), observed.jobUid());
        assertEquals("kumo-pod", observed.podName());
        assertEquals("pod-uid", observed.podUid());
        var times = List.of(observed.jobCreatedAt(), observed.podReadyAt(), observed.startedAt(), observed.workingAt())
                .stream().map(java.time.Instant::parse).toList();
        assertEquals(times.stream().sorted().toList(), times);
        assertFalse(new ObjectMapper().writeValueAsString(observed).contains("synthetic-input"));
        var pod = new ObjectMapper().readTree(manifest).at("/spec/template/spec");
        assertEquals("kumo-worker", pod.path("serviceAccountName").asText());
        assertFalse(pod.path("automountServiceAccountToken").asBoolean(true));
        assertFalse(Files.exists(dir.resolve("deleted")));
    }

    @Test
    void secretReferencesOnlyAndRecoveryOfExactAttempt(@TempDir Path dir) throws Exception {
        var transport = transport(dir, "secret", 20);
        transport.send(INPUT, new Attempt.Events(INPUT));
        var spec = new ObjectMapper().readTree(dir.resolve("job").toFile()).at("/spec/template/spec");
        var env = spec.at("/containers/0/env");
        assertEquals(4, env.size());
        for (int i = 1; i < 4; i++) {
            var ref = env.get(i).at("/valueFrom/secretKeyRef");
            assertEquals("kumo-model", ref.path("name").asText());
            assertEquals(env.get(i).path("name"), ref.path("key"));
            assertFalse(env.get(i).has("value"));
        }
        transport.recover("run", "foreign");
        assertFalse(Files.exists(dir.resolve("deleted")));
        transport.recover(INPUT.runId(), INPUT.attemptId());
        assertTrue(Files.exists(dir.resolve("deleted")));
    }

    @Test
    void requireJobAndWorkerSuccess(@TempDir Path root) throws Exception {
        for (String mode : List.of("owner", "exit", "job", "double", "deadline", "hold")) {
            var dir = Files.createDirectory(root.resolve(mode));
            var outcome = execution(dir, mode, mode.equals("hold") ? 3 : 20).run(INPUT, ignored -> {});
            assertEquals("failed", outcome.status(), mode);
            assertEquals("job-uid", outcome.dispatch().jobUid());
            if (mode.equals("owner")) assertNull(outcome.dispatch().podName());
            else assertEquals("pod-uid", outcome.dispatch().podUid());
            assertEquals(mode.equals("deadline") || mode.equals("hold") ? "timeout" : "unknown", outcome.diagnostic().code());
            assertTrue(Files.exists(dir.resolve("deleted")), mode);
            assertEquals(!mode.equals("owner"), Files.exists(dir.resolve("attached")), mode);
        }
    }

    @Test
    void cannotConfirmCancellationUntilReconciliation(@TempDir Path dir) throws Exception {
        var task = new FutureTask<>(() -> execution(dir, "unavailable", 35).run(INPUT, ignored -> {}));
        Thread runner = Thread.startVirtualThread(task);
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (!Files.exists(dir.resolve("attached")) && System.nanoTime() < until && !task.isDone()) Thread.sleep(30);
        runner.interrupt();
        var pending = task.get(25, TimeUnit.SECONDS);
        assertEquals("cleanup_pending", pending.status());
        assertEquals("cleanup", pending.diagnostic().stage());
        assertFalse(pending.diagnostic().retryable());
        assertFalse(Files.exists(dir.resolve("deleted")));
        transport(dir,"hold",35).recover(INPUT.runId(),INPUT.attemptId());
        assertTrue(Files.exists(dir.resolve("deleted")));
    }

    @Test
    void cancellationCleansOnlyThisJob(@TempDir Path dir) throws Exception {
        var task = new FutureTask<>(() -> execution(dir, "hold", 35).run(INPUT, ignored -> {}));
        Thread runner = Thread.startVirtualThread(task);
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (!Files.exists(dir.resolve("attached")) && System.nanoTime() < until && !task.isDone()) Thread.sleep(30);
        runner.interrupt();
        assertEquals("cancelled", task.get(25, TimeUnit.SECONDS).status());
        assertTrue(Files.exists(dir.resolve("deleted")));
    }
}
