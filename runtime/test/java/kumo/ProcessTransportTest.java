package kumo;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(20)
class ProcessTransportTest {
    private static final Attempt INPUT = new Attempt(1, "run-1", "try-1", "analyst", "draft",
            0, "hello", null, null, List.of());

    private static ProcessTransport fixture(String mode, Duration limit) {
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        return new ProcessTransport(List.of(java, "-cp", System.getProperty("java.class.path"),
                Fixture.class.getName(), mode), limit);
    }

    @Test
    void childProcessesGetNoBusinessCredentials() {
        var builder = new ProcessBuilder();
        var env = builder.environment();
        env.clear();
        for (String key : List.of("KUMO_CLIENT_WRITER", "KUMO_ORIGIN_CATALOG", "kumo_upstream_catalog",
                "KUMO_ACCESS_PASSWORD", "KUMO_ADMIN_PASSWORD", "KUMO_MODEL_ID", "KUMO_MODEL_KEY",
                "KUMO_MCP_CONFIG", "KUMO_CREDENTIAL_KEY", "KUMO_MYSQL_PASSWORD", "KUMO_JDBC_URL",
                "PATH")) env.put(key, "fixture");
        ProcessTransport.removeServerCredentials(builder);
        assertEquals(java.util.Set.of("PATH"), env.keySet());
    }

    @Test
    void pipesDrainBeforeExit() throws Exception {
        var transport = fixture("large", Duration.ofSeconds(10));
        var large = new Attempt(1, "run-1", "try-1", "analyst", "draft",
                0, "hello".repeat(32768), null, null, List.of());
        var events = new Attempt.Events(large);
        long pid = transport.send(large, events);
        assertEquals(131072, events.terminal().get("output").textValue().length());
        assertFalse(ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false));
    }

    @Test
    void rejectsBadExitTruncatedOrOversizeLineAndHungWorker() {
        for (String mode : List.of("exit", "partial", "oversize", "hang")) {
            var transport = fixture(mode, Duration.ofSeconds(3));
            var error = assertThrows(IOException.class, () -> transport.send(INPUT, new Attempt.Events(INPUT)));
            assertFalse(error.toString().contains("private"));
            if (mode.equals("hang")) assertEquals("Worker timed out", error.getMessage());
        }
    }

    public static class Fixture {
        public static void main(String[] args) throws Exception {
            System.err.print("private".repeat(65536));
            String output = args[0].equals("large") ? "ok".repeat(65536) : "ok";
            System.out.print("""
                    {"protocol":1,"runId":"run-1","attemptId":"try-1","inputVersion":0,"type":"result","output":"%s"}"""
                    .formatted(output));
            if (args[0].equals("partial")) return;
            System.out.println();
            if (System.in.readAllBytes().length == 0) System.exit(2);
            switch (args[0]) {
                case "exit" -> System.exit(19);
                case "oversize" -> System.out.println("private".repeat(180000));
                case "hang" -> Thread.sleep(60_000);
            }
        }
    }
}
