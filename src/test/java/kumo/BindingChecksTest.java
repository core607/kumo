package kumo;

import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static kumo.Access.JSON;
import static org.junit.jupiter.api.Assertions.*;

class BindingChecksTest {
    @Test void aJobBindingCannotMoveToLocalAndDoesNotExposeNodesToEnvironmentEditors(@TempDir Path dir)
            throws Exception {
        var deployment = new Execution("kubernetes", "python-probe", (attempt, events) -> fail("No Worker expected"));
        var env = Map.of("KUMO_WORKER_IMAGE", "example.invalid/worker:1");
        var registry = new Registry(dir, deployment, env);
        registry.workers = new WorkerDispatch(dir, registry, deployment, "python", env);
        var host = new ExampleAccess(registry);
        var directory = new Integrations(dir, registry, deployment, host);
        var api = new ConsoleApi(deployment, registry, null, null, directory, null, null, false);
        var admin = new Accounts.Identity("admin", "管理员", Set.of("*"), 1, 1);
        var editor = new Accounts.Identity("alice", "运维", Set.of("environments.edit"), 1, 1);
        var engine = registry.engines.publish(JSON.createObjectNode().put("id", "").put("version", 0)
                .put("name", "专用").put("image", "example.invalid/custom:1").put("enabled", true), false, false);
        new BindingChecks(api, admin).agent("analyst", engine.id(), true);
        registry.publish("analyst", 1, "需求分析", "", null, true, null, null, null, "admin", engine.id());

        var request = JSON.valueToTree(registry.workers.environments.list().getFirst());
        ((com.fasterxml.jackson.databind.node.ObjectNode) request).put("location", "local").put("clusterId", "")
                .put("namespace", "");
        var denied = assertThrows(Registry.Conflict.class, () -> new PlatformApi(api, admin)
                .write("/execution-environments", request));
        assertTrue(denied.getMessage().contains("订单示例 · 需求分析"));
        assertFalse(denied.getMessage().contains("技术设计"));
        var redacted = assertThrows(Registry.Conflict.class, () -> new PlatformApi(api, editor)
                .write("/execution-environments", request));
        assertFalse(redacted.getMessage().contains("订单示例"));
        assertTrue(redacted.getMessage().contains("Kubernetes"));
        assertEquals("kubernetes", registry.workers.environments.list().getFirst().location());
    }
}
