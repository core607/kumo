package kumo;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Only the launcher chooses a program. Neither command nor environment comes from a business request. */
final class PythonWorker {
    static Execution probe(String python) {
        return BuiltinHarness.local("python-probe", python, Map.of());
    }

    static Execution selfCheck(String python, int timeoutSeconds) {
        return BuiltinHarness.selfCheck(python, timeoutSeconds);
    }

    static Execution configured(String provider, String python, Path script, Duration timeout,
                                Map<String, String> configuration) {
        var source = script.toAbsolutePath().normalize();
        if (!Files.isRegularFile(source)) throw new IllegalArgumentException("Missing worker file");
        var argv = List.of(python, "-I", "-B", "-u", "-X", "utf8", source.toString());
        return new Execution("local", provider, (input, events) -> {
            Path temp = Files.createTempDirectory("kumo-attempt-");
            try {
                var env = new HashMap<>(configuration);
                for (String key : List.of("PATH", "SystemRoot", "WINDIR", "LANG", "LC_ALL")) {
                    String value = System.getenv(key);
                    if (value != null) env.put(key, value);
                }
                for (String key : List.of("HOME", "USERPROFILE", "TMP", "TEMP", "TMPDIR",
                        "APPDATA", "LOCALAPPDATA", "XDG_CONFIG_HOME", "XDG_CACHE_HOME")) {
                    env.put(key, temp.toString());
                }
                return new ProcessTransport(argv, timeout, temp, env).send(input, events);
            } finally {
                removeAttemptFiles(temp);
            }
        });
    }

    private static void removeAttemptFiles(Path root) throws IOException {
        List<Path> paths;
        try (var entries = Files.walk(root)) {
            paths = entries.sorted(Comparator.reverseOrder()).toList();
        }
        for (Path path : paths) Files.deleteIfExists(path);
    }
}
