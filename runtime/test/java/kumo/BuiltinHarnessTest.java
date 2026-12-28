package kumo;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static kumo.BuiltinHarness.*;
import static org.junit.jupiter.api.Assertions.*;

class BuiltinHarnessTest {
    private static final String PYTHON = System.getenv().getOrDefault("PYTHON",
            System.getProperty("os.name").startsWith("Windows") ? "python" : "python3");
    private static final Map<String,String> MODEL = Map.of("KUMO_MODEL_REF", "model1", "KUMO_MODEL_ID", "selected",
            "KUMO_MODEL_URL", "https://model.example/api", "KUMO_MODEL_KEY", "fixture",
            "KUMO_MODEL_THINKING", "auto", "KUMO_MODEL_CONTEXT", "4096", "KUMO_MODEL_OUTPUT", "1024",
            "KUMO_MODEL_TOOLS", "true", "KUMO_MCP_TOOLS", "kumo.read_policy", "KUMO_MCP_CONFIG", "{}");

    @Test void pinnedSdkSettingsReachAnIsolatedProcess(@TempDir Path dir) throws Exception {
        var supplied = new HashMap<>(MODEL);
        supplied.put("KUMO_MODEL_IDS", "unrelated");
        supplied.put("KUMO_ADMIN_PASSWORD", "unrelated");
        supplied.put("KUMO_MOCK", "1");
        var selected = localSettings(false, supplied);
        assertEquals(MODEL, selected);
        var script = Files.writeString(dir.resolve("fixture.py"), """
                import json, os, sys
                request = json.load(sys.stdin)
                assert os.environ['KUMO_MODEL_KEY'] == 'fixture'
                keys = sorted(k for k in os.environ if k.startswith('KUMO_'))
                response = {k:request[k] for k in ('protocol','runId','attemptId','inputVersion')}
                print(json.dumps(dict(response,type='result',output=','.join(keys))))
                """);
        var worker = PythonWorker.configured(provider(false), PYTHON, script, Duration.ofSeconds(10), selected);
        var input = new Attempt(1, "run", "attempt", "writer", "invoke", 0, "test", null, null, List.of());
        var result = worker.run(input, ignored -> {});
        assertEquals("succeeded", result.status());
        assertEquals(String.join(",", new TreeSet<>(MODEL.keySet())), result.output());
        assertEquals(MODEL, settings(provider(false), MODEL));
        assertFalse(localSettings(true, supplied).containsKey("KUMO_MODEL_KEY"));
        assertThrows(IllegalArgumentException.class, () -> localSettings(false, Map.of()));
    }

    @Test void customJobsAreIndependentOfSdkSetupAndProbesNeverReceiveCredentials() {
        for (String provider : List.of(provider(false), provider(true), "custom")) assertTrue(supportsModel(provider));
        for (String provider : List.of("offline", "python-probe", "unknown")) assertFalse(supportsModel(provider));
        assertEquals(MODEL, settings("custom", MODEL));
        assertTrue(settings("custom", Map.of()).isEmpty());
        assertThrows(IllegalArgumentException.class, () -> settings("custom", Map.of("KUMO_ADMIN_PASSWORD", "fixture")));
        assertThrows(IllegalArgumentException.class, () -> settings("python-probe", MODEL));
        assertThrows(IllegalArgumentException.class, () -> local("custom", PYTHON, Map.of()));
        assertThrows(IllegalArgumentException.class, () -> validateTarget(provider(true), true));
        assertThrows(IllegalArgumentException.class, () -> podEnvironment("custom", true, true, 30));
        for (String provider : List.of("custom", "python-probe", provider(false))) {
            var vars = podEnvironment(provider, true, false, 30);
            assertEquals(List.of("KUMO_PROVIDER", "KUMO_CHANNEL_TIMEOUT"), vars.stream().map(e -> e.get("name")).toList());
        }
        assertEquals(provider(false), BuiltinHarness.local(provider(false), PYTHON, MODEL).provider());
        assertEquals(provider(true), local(provider(true), PYTHON, MODEL).provider());
        assertEquals(15, timeout(PythonWorker.probe(PYTHON)));
    }
}
