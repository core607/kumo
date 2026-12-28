package kumo;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(30)
class PythonTransportTest {
    private static final String PYTHON = System.getenv().getOrDefault("PYTHON",
            System.getProperty("os.name").startsWith("Windows") ? "python" : "python3");
    private static final Path SCRIPT = Path.of("src/test/resources/transport_probe.py").toAbsolutePath();
    private static final String MARKER = "换行\n\"审批意见\" '$()' && <保留原文>";

    @TempDir
    Path dir;

    private static Attempt request(String text) {
        return new Attempt(1, "run-23", "try-2", "analyst", "draft", 0, text, null, null, List.of());
    }

    private Execution probe(String mode, int seconds) {
        var args = List.of(PYTHON, "-I", "-B", "-u", SCRIPT.toString(), mode, dir.resolve(mode).toString());
        return new Execution("local", "probe", new ProcessTransport(args, Duration.ofSeconds(seconds)));
    }

    private static void assertExited(long pid) throws Exception {
        assertTrue(pid > 0 && pid != ProcessHandle.current().pid());
        var handle = ProcessHandle.of(pid);
        if (handle.isPresent() && handle.get().isAlive()) {
            handle.get().onExit().get(3, TimeUnit.SECONDS);
        }
        assertFalse(handle.map(ProcessHandle::isAlive).orElse(false), "Probe still alive: " + pid);
    }

    @Test
    void largeUtf8RequestAndReplyDrainIndependently() throws Exception {
        var progress = new ArrayList<String>();
        String text = MARKER.repeat(8192);
        var outcome = probe("echo", 10).run(request(text), progress::add);
        assertEquals("succeeded", outcome.status());
        assertEquals(List.of("started", "working"), progress);
        assertTrue(text.equals(outcome.output()), "UTF-8 reply changed or leaked stderr");
        assertEquals(Long.toString(outcome.pid()), Files.readString(dir.resolve("echo")));
        assertExited(outcome.pid());
    }

    @Test
    void brokenStreamsNeverProduceAnAnswer() throws Exception {
        for (String mode : List.of("malformed", "old", "protocol", "version", "empty", "missing", "duplicate", "exit")) {
            var progress = new ArrayList<String>();
            var outcome = probe(mode, 5).run(request(MARKER), progress::add);
            assertEquals(List.of("started"), progress, mode);
            assertEquals("failed", outcome.status(), mode);
            assertEquals("unknown", outcome.diagnostic().code());
            assertFalse(outcome.output().contains("private") || outcome.output().contains(MARKER), mode);
            assertExited(Long.parseLong(Files.readString(dir.resolve(mode))));
        }
        var missing = new ProcessTransport(List.of(dir.resolve("no-interpreter").toString()), Duration.ofSeconds(2));
        var unavailable = new Execution("local", "probe", missing).run(request(MARKER), stage -> fail(stage));
        assertEquals("failed", unavailable.status());
        assertEquals("environment_unavailable", unavailable.diagnostic().code());
    }

    @Test
    void cancellationStopsWorkerAndCli() throws Exception {
        stopTree(true);
    }

    @Test
    void timeoutStopsWorkerAndCli() throws Exception {
        stopTree(false);
    }

    private void stopTree(boolean cancel) throws Exception {
        var started = new CountDownLatch(1);
        var execution = probe("hang", cancel ? 20 : 5);
        var task = new FutureTask<>(() -> execution.run(request(MARKER), stage -> started.countDown()));
        var thread = Thread.ofPlatform().daemon().start(task);
        try {
            assertTrue(started.await(8, TimeUnit.SECONDS), "Worker did not announce startup");
            String[] pids = Files.readString(dir.resolve("hang")).split(" ");
            assertEquals(2, pids.length);
            if (cancel) thread.interrupt();
            var outcome = task.get(10, TimeUnit.SECONDS);
            for (String pid : pids) assertExited(Long.parseLong(pid));
            assertEquals(cancel ? "cancelled" : "failed", outcome.status());
            assertEquals(cancel ? "cancelled" : "timeout", outcome.diagnostic().code());
            assertFalse(outcome.output().contains("unconfirmed"));
        } finally {
            thread.interrupt();
        }
    }
}
