package kumo;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class CapabilitiesTest {
    private static final Execution SDK = new Execution("local", "codebuddy-mock", null);
    private static final List<String> TOOLS = List.of("kumo.read_policy");
    private static final List<Capabilities.Skill> REFS = List.of(new Capabilities.Skill("editor", "1.0", null));

    @Test
    void snapshotsRetainOnlyReferencesAndBindTheOriginalContent(@TempDir Path dir) throws Exception {
        Path skills = Files.createDirectory(dir.resolve("approved"));
        Path file = Files.writeString(skills.resolve("editor@1.0.md"), "trusted instruction");
        var settings = Map.of("KUMO_MODEL_ID", "main", "KUMO_MODEL_IDS", "alt", "KUMO_MCP_TOOLS", TOOLS.getFirst(),
                "KUMO_SKILL_DIR", skills.toString(), "KUMO_MODEL_KEY", "private key");
        var registry = new Registry(dir, SDK, settings);
        var initial = registry.publish("custom", 0, "Writer", "guide", "default", true, "alt", REFS, TOOLS);
        var binding = registry.bind("custom");
        assertEquals("shared-admin", initial.updatedBy());
        assertEquals(64, initial.skills().getFirst().sha256().length());
        assertEquals(initial.skills(), binding.pin().skills());
        assertEquals(TOOLS, binding.pin().mcpTools());
        var toggled = registry.publish("custom", 1, "Writer", "guide", "default", false, null, null, null);
        assertEquals(initial.skills(), toggled.skills());
        assertEquals("alt", toggled.model());
        assertThrows(Registry.Conflict.class, () -> registry.bind("custom"));
        registry.publish("custom", 2, "Writer", "guide", "default", true, null, null, null);
        Files.writeString(file, "replacement");
        var request = new Attempt(1, "task", "worker", "custom", "invoke", 0, "input", null, null, List.of());
        var wire = new ObjectMapper().readTree(request.bind(binding).encode());
        assertEquals("alt", wire.get("model").asText());
        assertTrue(wire.get("skillText").asText().contains("trusted instruction"));
        assertEquals(TOOLS.getFirst(), wire.get("mcpTools").get(0).asText());
        String stored = Files.readString(dir.resolve("registry.json"));
        assertFalse(stored.contains("trusted instruction") || stored.contains("private key") || stored.contains("approved"));
        var restarted = new Registry(dir, SDK, settings);
        assertThrows(Registry.Conflict.class, () -> restarted.bind("custom"));
        restarted.publish("custom", 3, "Writer", "", "default", true, "", List.of(), List.of());
        assertEquals("main", restarted.bind("custom").pin().model());
        assertTrue(restarted.bind("custom").pin().mcpTools().isEmpty());
    }

    @Test
    void catalogAndPublishRejectUnapprovedOrOutOfScopeCapabilities(@TempDir Path dir) throws Exception {
        var registry = new Registry(dir, Execution.offline(), Map.of("KUMO_MODEL_IDS", "other", "KUMO_MCP_TOOLS", TOOLS.getFirst()));
        assertTrue(registry.capabilities.view.models().isEmpty());
        assertThrows(Registry.Conflict.class, () -> registry.publish("test", 0, "Writer", "", "default", true, "other", null, null));
        assertThrows(Registry.Conflict.class, () -> registry.publish("test", 0, "Writer", "", "default", true, "", REFS, null));
        assertThrows(Registry.Conflict.class, () -> registry.publish("test", 0, "Writer", "", "default", true, "", null, TOOLS));
        assertTrue(registry.versions("agents", "test").isEmpty());
        assertThrows(IllegalArgumentException.class, () -> new Capabilities("ok", Map.of("KUMO_MODEL_IDS", "not valid")));
        assertThrows(IllegalArgumentException.class, () -> new Capabilities("ok", Map.of("KUMO_MCP_TOOLS", "shell")));
        Path skills = Files.createDirectory(dir.resolve("skills"));
        Files.writeString(skills.resolve("writer@1.md"), "a".repeat(8193));
        assertThrows(IOException.class, () -> new Capabilities("ok", Map.of("KUMO_SKILL_DIR", skills.toString())));
    }
}
