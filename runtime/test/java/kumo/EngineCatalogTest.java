package kumo;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class EngineCatalogTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test void changingTheDeploymentImageLeavesAcceptedRunsReproducible(@TempDir Path root) throws Exception {
        var first = new EngineCatalog(root, "vendor/worker:v1").resolve("builtin");
        var next = new EngineCatalog(root, "vendor/worker:v2");
        assertEquals(first, next.pinned("builtin", 1));
        assertEquals("vendor/worker:v2", next.resolve("builtin").image());
        assertEquals(2, new EngineCatalog(root, "vendor/worker:v2").resolve("builtin").version());
    }

    @Test void acceptedEngineDoesNotFollowLaterEdits(@TempDir Path folder) throws Exception {
        var catalog = new EngineCatalog(folder, "vendor/default:v1");
        var payload = JSON.createObjectNode().put("name", "Internal harness").put("id", "")
                .put("enabled", true).put("version", 0).put("image", "registry.example:5000/unit/adapter:v1");
        var first = catalog.publish(payload, false, false);
        var off = payload.put("id", first.id()).put("image", "registry.example:5000/unit/adapter:v2")
                .put("version", 1).put("enabled", false);
        var second = catalog.publish(off, false, true);
        assertThrows(Registry.Conflict.class, () -> catalog.publish(off, false, true));
        assertThrows(Registry.Conflict.class, () -> catalog.resolve(first.id()));
        var reloaded = new EngineCatalog(folder, null);
        assertEquals(first, reloaded.pinned(first.id(), 1));
        var removal = JSON.createObjectNode().put("id", first.id()).put("version", second.version());
        assertThrows(Registry.Conflict.class, () -> reloaded.publish(removal, true, true));
        reloaded.publish(removal, true, false);
        assertEquals(1, reloaded.list().size());
        assertThrows(Registry.Conflict.class, () -> reloaded.publish(removal.put("id", "builtin").put("version", 1), true, false));
        for (var image : List.of("", "fake", "--override:v1", "vendor/img:1 --shell", "img@sha256:123")) {
            assertThrows(IllegalArgumentException.class, () -> EngineCatalog.image(image));
        }
    }

    @Test void generatedAgentHasOneStableIdentityAndPreservesDeletedVersions(@TempDir Path dir) throws Exception {
        var config = new Registry(dir, Execution.offline(), Map.of());
        var first = config.publish("", 0, "文档", "输出正文", null, true, null, null, null, "admin", "builtin");
        assertTrue(first.id().matches("a_[a-f0-9]{32}"));
        assertEquals("builtin", config.bind(first.id()).pin().engineId());
        config.removeAgent(first.id(), 1, "admin");
        var restored = new Registry(dir, Execution.offline(), Map.of());
        assertTrue(restored.current().agents().stream().noneMatch(a -> a.id().equals(first.id())));
        assertEquals(first, restored.versions("agents", first.id()).getFirst());
        assertThrows(Registry.Conflict.class, () -> restored.bind(first.id()));
        assertThrows(Registry.Conflict.class, () -> restored.removeAgent("analyst", 1, "admin"));
        assertThrows(Registry.Conflict.class, () -> restored.publish("", 0, "测试", "测试", null, true, null,
                null, null, "admin", "unknown"));
    }
}
