package kumo;

import java.nio.file.Path;
import java.time.Duration;
import java.util.*;

/** Translates a trusted engine selection into the fixed local and Pod worker contracts. */
final class BuiltinHarness {
    private static final String REAL = "codebuddy", MOCK = "codebuddy-mock";
    private static final String PROBE = "python-probe", CUSTOM = "custom";
    private static final List<String> REQUIRED = List.of("KUMO_MODEL_ID", "KUMO_MODEL_KEY", "KUMO_MODEL_URL");
    private static final Set<String> SETTINGS = Set.of("KUMO_MODEL_REF", "KUMO_MODEL_ID", "KUMO_MODEL_URL",
            "KUMO_MODEL_KEY", "KUMO_MODEL_THINKING", "KUMO_MODEL_CONTEXT", "KUMO_MODEL_OUTPUT",
            "KUMO_MODEL_TOOLS", "KUMO_MCP_TOOLS", "KUMO_MCP_CONFIG");

    private BuiltinHarness() {}

    static String provider(boolean mock) { return mock ? MOCK : REAL; }

    static boolean supportsModel(String provider) {
        return REAL.equals(provider) || MOCK.equals(provider) || CUSTOM.equals(provider);
    }

    static void validateTarget(String provider, boolean job) {
        boolean valid = PROBE.equals(provider) || REAL.equals(provider) ||
                (job ? CUSTOM.equals(provider) : MOCK.equals(provider) || "offline".equals(provider));
        if (!valid) throw new IllegalArgumentException("引擎不支持所选运行位置");
    }

    static int timeout(Execution execution) {
        if (execution.transport() instanceof JobTransport jobs) return jobs.timeoutSeconds();
        return supportsModel(execution.provider()) ? 75 : 15;
    }

    /** A custom image may consume any supported settings. It need not use a model or an SDK. */
    static Map<String,String> settings(String provider, Map<String,String> env) {
        validateTarget(provider, true);
        if (!SETTINGS.containsAll(env.keySet()) || PROBE.equals(provider) && !env.isEmpty())
            throw new IllegalArgumentException("Invalid worker configuration");
        return Map.copyOf(env);
    }

    static List<Map<String,Object>> podEnvironment(String provider, boolean managed, boolean probe, int seconds) {
        validateTarget(provider, true);
        if (probe && !PROBE.equals(provider)) throw new IllegalArgumentException("环境自检只允许使用探针");
        var env = new ArrayList<Map<String,Object>>();
        env.add(Map.of("name", "KUMO_PROVIDER", "value", provider));
        if (managed) env.add(Map.of("name", "KUMO_CHANNEL_TIMEOUT", "value", Integer.toString(seconds)));
        if (probe) env.add(Map.of("name", "KUMO_ENVIRONMENT_CHECK", "value", "1"));
        // Legacy deployments reference an existing Secret. Managed invocations use the private channel.
        if (!managed && REAL.equals(provider)) {
            for (String key : REQUIRED)
                env.add(Map.of("name", key, "valueFrom", Map.of("secretKeyRef", Map.of("name", "kumo-model", "key", key))));
            for (String key : List.of("KUMO_MODEL_IDS", "KUMO_MCP_TOOLS")) {
                String value = System.getenv(key);
                if (value != null && !value.isEmpty()) env.add(Map.of("name", key, "value", value));
            }
        }
        return List.copyOf(env);
    }

    static Execution local(String provider, String python, Map<String,String> env) {
        validateTarget(provider, false);
        if ("offline".equals(provider)) return Execution.offline();
        if (PROBE.equals(provider)) return PythonWorker.configured(PROBE, python, Path.of("worker", "probe.py"),
                Duration.ofSeconds(15), Map.of());
        return codebuddy(python, MOCK.equals(provider), env);
    }

    static Execution selfCheck(String python, int seconds) {
        return PythonWorker.configured(PROBE, python, Path.of("worker", "probe.py"), Duration.ofSeconds(seconds),
                Map.of("KUMO_ENVIRONMENT_CHECK", "1"));
    }

    static Execution codebuddy(String python, boolean mock, Map<String,String> env) {
        return PythonWorker.configured(provider(mock), python, Path.of("worker", "codebuddy_runner.py"), Duration.ofSeconds(75),
                localSettings(mock, env));
    }

    static Map<String,String> localSettings(boolean mock, Map<String,String> env) {
        var config = new HashMap<String,String>();
        for (String name : SETTINGS) {
            if (mock && name.equals("KUMO_MODEL_KEY")) continue;
            String value = env.get(name);
            if (REQUIRED.contains(name) && (value == null || value.isBlank()))
                throw new IllegalArgumentException("Missing " + name);
            if (value != null) config.put(name, value);
        }
        if (!config.containsKey("KUMO_MODEL_REF") && env.containsKey("KUMO_MODEL_IDS"))
            config.put("KUMO_MODEL_IDS", env.get("KUMO_MODEL_IDS"));
        if (mock) config.put("KUMO_MOCK", "1");
        return Map.copyOf(config);
    }
}
