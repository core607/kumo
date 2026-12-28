package kumo;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

class ModelServicesTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Map<String, String> SEED = Map.of("KUMO_MODEL_URL", "https://first.invalid/v1",
            "KUMO_MODEL_ID", "fixture", "KUMO_MODEL_IDS", "fixture,second", "KUMO_MODEL_KEY", "synthetic-seed");

    private static ObjectNode change(String action, String id, int version) {
        return JSON.createObjectNode().put("action", action).put("id", id).put("version", version);
    }

    private static ObjectNode draft(String id, int version, String key) {
        return change("save", id, version).put("name", "新版模型").put("url", "https://other.invalid/v1")
                .put("modelId", "custom/model").put("apiKey", key).put("thinking", "high").put("contextLength", 131072)
                .put("maxOutputTokens", 8192).put("supportsToolCall", false).put("enabled", true);
    }

    @Test
    void seedsOnceAndDoesNotPublishOrDiscloseTestCredentials(@TempDir Path root) throws Exception {
        var models = new ModelServices(root, SEED);
        var initial = models.view();
        assertEquals(List.of("fixture", "second"), initial.items().stream().map(ModelServices.Model::id).toList());
        assertEquals("fixture", models.resolve("").id());
        assertEquals("synthetic-seed", models.environment("second", 1).get("KUMO_MODEL_KEY"));
        var request = draft("", 0, "synthetic-draft");
        var preview = models.preview(request);
        assertEquals("custom/model", preview.get("KUMO_MODEL_ID"));
        assertEquals("synthetic-draft", preview.get("KUMO_MODEL_KEY"));
        assertEquals("high", preview.get("KUMO_MODEL_THINKING"));
        assertEquals("131072", preview.get("KUMO_MODEL_CONTEXT"));
        assertEquals("8192", preview.get("KUMO_MODEL_OUTPUT"));
        assertEquals("false", preview.get("KUMO_MODEL_TOOLS"));
        assertEquals(initial, models.view());
        assertEquals(initial, new ModelServices(root, Map.of()).view());
        var saved = models.publish(request, Set.of());
        assertEquals(3, saved.items().size());
        assertFalse(JSON.writeValueAsString(saved).contains("synthetic"));
        String file = Files.readString(root.resolve("models.json"));
        assertFalse(file.contains("synthetic"));
        assertTrue(saved.items().getLast().hasKey());
        assertEquals(saved, new ModelServices(root, SEED).view());
    }

    @Test
    void blankKeyKeepsTheOldDestinationAndRotationRevokesOlderPins(@TempDir Path root) throws Exception {
        var models = new ModelServices(root, SEED);
        var original = models.publish(draft("", 0, "synthetic-first"), Set.of()).items().getLast();
        String id = original.id();
        assertEquals("fixture", models.view().defaultModel());
        var edit = draft(id, 1, "").put("modelId", "renamed");
        models.publish(edit, Set.of());
        var previous = models.environment(id, 1);
        assertEquals("custom/model", previous.get("KUMO_MODEL_ID"));
        assertEquals("renamed", models.environment(id, 2).get("KUMO_MODEL_ID"));
        assertEquals("synthetic-first", models.preview(edit.put("version", 2)).get("KUMO_MODEL_KEY"));
        var other = edit.put("url", "https://new.invalid/v1");
        assertThrows(Registry.Conflict.class, () -> models.preview(other));
        assertThrows(Registry.Conflict.class, () -> models.publish(other, Set.of()));
        models.publish(other.put("apiKey", "synthetic-new"), Set.of());
        var reloaded = new ModelServices(root, Map.of());
        assertThrows(Registry.Conflict.class, () -> reloaded.environment(id, 1));
        assertThrows(Registry.Conflict.class, () -> reloaded.environment(id, 2));
        assertEquals("synthetic-new", reloaded.environment(id, 3).get("KUMO_MODEL_KEY"));
        assertThrows(Registry.Conflict.class, () -> models.publish(other, Set.of()));
    }

    @Test
    void firstActivationNeedsConsentAndPausingCannotRevertToTheTestWorker(@TempDir Path root) throws Exception {
        var models = new ModelServices(root, Map.of());
        var draft = draft("", 0, "synthetic");
        assertThrows(Registry.Conflict.class, () -> models.publish(draft, Set.of()));
        var first = models.publish(draft.put("enabled", false), Set.of());
        String id = first.items().getFirst().id();
        assertEquals("", first.defaultModel());
        assertThrows(Registry.Conflict.class, () -> models.publish(change("enable", id, 1), Set.of()));
        assertThrows(Registry.Conflict.class, () -> models.publish(draft(id, 1, ""), Set.of()));
        models.publish(change("activateDefault", id, 1), Set.of());
        assertEquals(id, models.resolve("").id());
        var second = models.publish(draft("", 0, "other").put("enabled", false), Set.of()).items().getLast();
        assertThrows(Registry.Conflict.class, () -> models.publish(change("activateDefault", second.id(), 1), Set.of()));
        models.publish(change("pauseDefault", id, 2), Set.of());
        var paused = new ModelServices(root, Map.of());
        assertEquals(id, paused.view().defaultModel());
        assertThrows(Registry.Conflict.class, () -> paused.resolve(""));
        assertEquals("custom/model", paused.environment(id, 2).get("KUMO_MODEL_ID"));
        paused.publish(change("enable", id, 3), Set.of());
        assertEquals(id, paused.resolve("").id());
    }

    @Test
    void defaultAndDeletionAreGuardedWhileDisableAllowsAcceptedPins(@TempDir Path root) throws Exception {
        var models = new ModelServices(root, SEED);
        for (String action : List.of("disable", "delete"))
            assertThrows(Registry.Conflict.class, () -> models.publish(change(action, "fixture", 1), Set.of()));
        models.publish(change("disable", "second", 1), Set.of("second"));
        assertThrows(Registry.Conflict.class, () -> models.resolve("second"));
        assertThrows(Registry.Conflict.class, () -> models.publish(change("default", "second", 2), Set.of()));
        assertEquals("second", models.environment("second", 1).get("KUMO_MODEL_ID"));
        assertThrows(Registry.Conflict.class, () -> models.environment("second", 2));
        models.publish(change("enable", "second", 2), Set.of());
        models.publish(change("default", "second", 3), Set.of());
        assertEquals("second", models.resolve("").id());
        assertThrows(Registry.Conflict.class, () -> models.publish(change("delete", "fixture", 1), Set.of("fixture")));
        models.publish(change("delete", "fixture", 1), Set.of());
        var reloaded = new ModelServices(root, SEED);
        assertEquals(1, reloaded.view().items().size());
        assertThrows(Registry.Conflict.class, () -> reloaded.environment("fixture", 1));
        assertThrows(Registry.Conflict.class, () -> reloaded.resolve("fixture"));
    }

    @Test
    void oldPolicyCannotRestoreAnUnavailableModelOrOverrideAnExplicitSwitch(@TempDir Path root) throws Exception {
        var models = new ModelServices(root, SEED);
        var policy = new ResourcePolicy(1, 2, "second", List.of(), List.of(), List.of());
        assertEquals("second", models.view(policy).defaultModel());
        models.publish(change("default", "fixture", 1), Set.of(), policy);
        var restarted = new ModelServices(root, Map.of());
        assertEquals("fixture", restarted.view(policy).defaultModel());
        restarted.publish(change("disable", "second", 1), Set.of(), policy);
        var file = root.resolve("models.json");
        var old = (ObjectNode) JSON.readTree(file.toFile());
        old.remove("policyVersion");
        JSON.writeValue(file.toFile(), old);
        assertEquals("fixture", new ModelServices(root, Map.of()).view(policy).defaultModel());
    }

    @Test
    void invalidOptionsAndFailedPersistenceLeaveTheRegistryUntouched(@TempDir Path root) throws Exception {
        var models = new ModelServices(root, Map.of());
        var valid = draft("", 0, "synthetic").put("enabled", false);
        for (String url : List.of("http://127.0.0.1:9100", "https://user:private@example.org", "https://host?secret",
                "https://host/#token", "https://host:65536", "https://host/${KEY}")) {
            assertThrows(IllegalArgumentException.class, () -> models.preview(valid.deepCopy().put("url", url)));
        }
        for (var bad : List.of(valid.deepCopy().put("maxOutputTokens", -1), valid.deepCopy().put("contextLength", 1.5),
                valid.deepCopy().put("thinking", "bad"), valid.deepCopy().put("extra", 1),
                valid.deepCopy().put("modelId", "bad id"), valid.deepCopy().put("apiKey", "invalid\nkey"))) {
            assertThrows(IllegalArgumentException.class, () -> models.publish(bad, Set.of()));
        }
        Files.createDirectory(root.resolve("models.json"));
        assertThrows(IOException.class, () -> models.publish(valid, Set.of()));
        assertTrue(models.view().items().isEmpty());
    }

    @Test
    void externalKeysAreRequiredAgainAndTamperingWithTheBoundTargetFails(@TempDir Path root) throws Exception {
        var config = new HashMap<>(SEED);
        config.put("KUMO_CREDENTIAL_KEY", Base64.getEncoder().encodeToString(new byte[32]));
        new ModelServices(root, config);
        assertFalse(Files.exists(root.resolve("credentials.key")));
        assertThrows(IOException.class, () -> new ModelServices(root, SEED));
        var wrong = new HashMap<>(config);
        byte[] other = new byte[32];
        other[0] = 1;
        wrong.put("KUMO_CREDENTIAL_KEY", Base64.getEncoder().encodeToString(other));
        assertThrows(IOException.class, () -> new ModelServices(root, wrong));
        var file = root.resolve("models.json");
        Files.writeString(file, Files.readString(file).replace("first.invalid", "other.invalid"));
        assertThrows(IOException.class, () -> new ModelServices(root, config));
    }

    @Test
    void siteKeyIsPrivateAndCannotBeSilentlyRecreated(@TempDir Path root) throws Exception {
        var store = new CredentialStore(root, Map.of());
        String value = store.seal("cluster:v1", "sample");
        assertNotEquals(value, store.seal("cluster:v1", "sample"));
        assertEquals("sample", store.open("cluster:v1", value));
        assertThrows(IOException.class, () -> store.open("model:v1", value));
        Path file = root.resolve("credentials.key");
        if (file.getFileSystem().supportedFileAttributeViews().contains("posix"))
            assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file)));
        Files.delete(file);
        assertThrows(IOException.class, () -> new CredentialStore(root, Map.of()));
        assertFalse(Files.exists(file));
    }
}
