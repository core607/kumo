package kumo;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

class SkillCatalogTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    private static ObjectNode draft(String version, String text) {
        return JSON.createObjectNode().put("id", "editor").put("version", version).put("text", text);
    }

    private static ObjectNode reference(SkillCatalog.Item item) {
        return JSON.createObjectNode().put("id", item.id()).put("version", item.version()).put("sha256", item.sha256());
    }

    private static ObjectNode change(ObjectNode body, String action, int revision) {
        return body.put("action", action).put("revision", revision);
    }

    @Test
    void testLoadsTheSamePinnedTextWithoutPublishingOrCallingAModel(@TempDir Path data) throws IOException {
        var cap = new Capabilities("main", Map.of("KUMO_MCP_TOOLS", Capabilities.TOOL));
        var catalog = new SkillCatalog(data, cap);
        var draft = draft("1.2", "# 注意事项\n🗒 使用示例数据");
        var preview = catalog.test(draft);
        assertTrue(catalog.view().items().isEmpty());
        var view = catalog.publish(change(draft, "create", 0), Set.of());
        var first = view.items().getFirst();
        assertEquals(preview.get("sha256"), first.sha256());
        assertEquals(preview.get("bytes"), first.bytes());
        assertFalse(JSON.writeValueAsString(view).contains("示例数据"));
        assertTrue(catalog.read(reference(first)).get("text").contains("示例数据"));
        var pinned = cap.resolve(List.of(new Capabilities.Skill("editor", "1.2", null)));
        assertEquals(preview.get("text"), cap.validate("main", pinned, List.of(Capabilities.TOOL)));
        var next = change(draft("2", "new"), "edit", 1);
        catalog.publish(next, Set.of());
        assertEquals(preview.get("text"), cap.validate("main", pinned, List.of()));
        assertThrows(Registry.Conflict.class, () -> catalog.publish(next, Set.of()));
        assertThrows(Registry.Conflict.class, () -> catalog.publish(next.put("revision", 2), Set.of()));
        assertThrows(Registry.Conflict.class, () -> catalog.read(reference(first).put("sha256", "other")));
        var restored = new SkillCatalog(data, new Capabilities("", Map.of()));
        assertEquals(catalog.view(), restored.view());
        String contents = Files.readString(data.resolve("skills.json"));
        Files.writeString(data.resolve("skills.json"), contents.replace("new", "changed"));
        assertThrows(IOException.class, () -> new SkillCatalog(data, cap));
    }

    @Test
    void readsDeploymentFilesInPlaceAndMigratesOldRestrictionsOnlyOnce(@TempDir Path data) throws IOException {
        var directory = Files.createDirectory(data.resolve("approved"));
        var file = Files.writeString(directory.resolve("editor@1.md"), "deployment body");
        var config = Map.of("KUMO_SKILL_DIR", directory.toString());
        Registry.save(data.resolve("policy.json"), new ResourcePolicy(1, 1, "", List.of("editor@1"), List.of(), List.of()));
        var cap = new Capabilities("", config);
        var catalog = new SkillCatalog(data, cap);
        var item = catalog.view().items().getFirst();
        assertEquals("deployment", item.source());
        assertFalse(item.enabled());
        assertTrue(cap.view.skills().isEmpty());
        catalog.publish(change(reference(item), "enable", 0), Set.of());
        var selected = cap.view.skills();
        assertEquals(1, selected.size());
        assertThrows(Registry.Conflict.class, () -> catalog.publish(change(reference(item), "delete", 1), Set.of()));
        catalog.publish(change(draft("2", "console body"), "edit", 1), Set.of());
        assertEquals("deployment body", Files.readString(file));
        assertFalse(Files.readString(data.resolve("skills.json")).contains("deployment body"));
        Files.writeString(file, "changed externally");
        cap = new Capabilities("", config);
        var restarted = new SkillCatalog(data, cap);
        assertTrue(restarted.view().items().getFirst().enabled());
        assertEquals(2, cap.view.skills().size());
        var current = cap;
        assertThrows(Registry.Conflict.class, () -> current.validate("", selected, List.of()));
    }

    @Test
    void disableAndDeleteRejectNewBindingsButPreserveTheHandedOffContent(@TempDir Path data) throws IOException {
        var cap = new Capabilities("", Map.of());
        var catalog = new SkillCatalog(data, cap);
        var item = catalog.publish(change(draft("1", "data"), "create", 0), Set.of()).items().getFirst();
        var selected = cap.view.skills();
        var handedOff = cap.validate("", selected, List.of());
        catalog.publish(change(reference(item), "disable", 1), Set.of("editor@1"));
        assertTrue(handedOff.endsWith("data"));
        assertThrows(Registry.Conflict.class, () -> cap.resolve(selected));
        assertThrows(Registry.Conflict.class, () -> cap.validate("", selected, List.of()));
        var delete = change(reference(item), "delete", 2);
        assertThrows(Registry.Conflict.class, () -> catalog.publish(delete, Set.of("editor@1")));
        assertTrue(catalog.publish(delete, Set.of()).items().isEmpty());
        var restored = new SkillCatalog(data, cap);
        assertTrue(restored.view().items().isEmpty());
        assertThrows(Registry.Conflict.class, () -> restored.publish(change(draft("1", "again"), "create", 3), Set.of()));
    }

    @Test
    void rejectsBadDocumentsAndNeverActivatesAnUncommittedVersion(@TempDir Path data) throws IOException {
        var cap = new Capabilities("", Map.of());
        var catalog = new SkillCatalog(data, cap);
        assertEquals(8192, catalog.test(draft("1", "🗒".repeat(2048))).get("bytes"));
        for (var bad : List.of(draft("1", "文".repeat(3000)), draft("../1", "text"), draft("1", " "),
                draft("1", "\u0000"), draft("1", "\uD800"), draft("1", "test").put("id", "../item")))
            assertThrows(IllegalArgumentException.class, () -> catalog.test(bad));
        Files.delete(data.resolve("skills.json"));
        Files.createDirectory(data.resolve("skills.json"));
        assertThrows(IOException.class, () -> catalog.publish(change(draft("1", "valid"), "create", 0), Set.of()));
        assertTrue(cap.view.skills().isEmpty());
        assertEquals(0, catalog.view().revision());
    }
}
