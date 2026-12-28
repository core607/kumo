package kumo;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.*;

import static java.util.concurrent.TimeUnit.*;
import static org.junit.jupiter.api.Assertions.*;

class ResourcePolicyTest {
    private static final Execution SDK = new Execution("local", "codebuddy-mock", null);
    private static final List<String> TOOLS = List.of(Capabilities.TOOL);
    private static final List<Capabilities.Skill> SKILLS = List.of(new Capabilities.Skill("editor", "1", null));
    private static final Map<String, String> MODELS = Map.of("KUMO_MODEL_ID", "main", "KUMO_MODEL_IDS", "alt", "KUMO_MAX_JOBS", "2");

    private static Map<String, String> deployment(Path dir) throws IOException {
        var skills = Files.createDirectory(dir.resolve("skills"));
        Files.writeString(skills.resolve("editor@1.md"), "private skill");
        Files.writeString(skills.resolve("editor@2.md"), "latest");
        return Map.of("KUMO_SKILL_DIR", skills.toString(), "KUMO_MCP_TOOLS", Capabilities.TOOL,
                "KUMO_MODEL_ID", "main", "KUMO_MODEL_IDS", "alt,legacy", "KUMO_MAX_JOBS", "2");
    }

    private static ResourcePolicy policy(int version, int limit, String model) {
        return new ResourcePolicy(version, limit, model, List.of(), List.of(), List.of());
    }

    @Test
    void changesAffectNewBindingsAndPublicationsButRetainHistory(@TempDir Path dir) throws Exception {
        var registry = new Registry(dir, SDK, deployment(dir));
        registry.publish("fixed", 0, "Writer", "", "default", true, "main", null, null);
        var skill = registry.publish("skill", 0, "Editor", "", "default", true, "", SKILLS, null);
        registry.publish("tool", 0, "Reader", "", "default", true, "", null, TOOLS);
        var bound = registry.bind("skill");
        var before = registry.snapshot();
        var next = registry.publish(new ResourcePolicy(0, 1, "alt", List.of("editor@1"), TOOLS, List.of("main")));
        assertEquals(1, next.version());
        assertEquals(next, registry.snapshot().policy());
        assertNotEquals(before.instanceId(), registry.snapshot().instanceId());
        assertEquals("main", bound.pin().model());
        assertEquals("alt", registry.bind("analyst").pin().model());
        for (var id : List.of("fixed", "skill", "tool"))
            assertThrows(Registry.Conflict.class, () -> registry.bind(id));
        assertThrows(Registry.Conflict.class, () -> registry.publish("x", 0, "X", "", "default", true, "main", null, null));
        assertThrows(Registry.Conflict.class, () -> registry.publish("x", 0, "X", "", "default", true, "", SKILLS, null));
        assertThrows(Registry.Conflict.class, () -> registry.publish("x", 0, "X", "", "default", true, "", null, TOOLS));
        var allowed = List.of(new Capabilities.Skill("editor", "2", null));
        registry.publish("x", 0, "X", "", "default", true, "", allowed, null);
        assertTrue(registry.bind("x").skillText().contains("latest"));
        assertFalse(registry.publish("skill", 1, "Editor", "", "default", false, null, null, null).enabled());
        assertEquals(skill, registry.versions("agents", "skill").getFirst());
        assertFalse(Files.readString(dir.resolve("policy.json")).contains("private skill"));
    }

    @Test
    void removedCapabilitiesStayDeniedAcrossDeploymentChanges(@TempDir Path dir) throws Exception {
        var settings = deployment(dir);
        var registry = new Registry(dir, SDK, settings);
        var saved = registry.publish(new ResourcePolicy(0, 2, "alt", List.of("editor@1"), TOOLS, List.of("legacy")));
        assertEquals(saved, new Registry(dir, SDK, settings).snapshot().policy());
        var smaller = new Registry(dir, SDK, Map.of("KUMO_MODEL_ID", "main", "KUMO_MAX_JOBS", "1"));
        assertEquals(policy(1, 1, "alt"), smaller.snapshot().policy());
        assertThrows(Registry.Conflict.class, () -> smaller.bind("analyst"));
        smaller.publish(policy(1, 1, "main"));
        var restored = new Registry(dir, SDK, settings);
        assertEquals(new ResourcePolicy(2, 1, "main", List.of("editor@1"), TOOLS, List.of("legacy")),
                restored.snapshot().policy());
        assertThrows(Registry.Conflict.class, () -> new Registry(dir, Execution.offline(), Map.of()).bind("analyst"));
    }

    @Test
    void rejectsUnknownEntriesMalformedValuesStaleVersionsAndFailedWrites(@TempDir Path dir) throws Exception {
        var registry = new Registry(dir, SDK, MODELS);
        var original = registry.snapshot();
        assertThrows(Registry.Conflict.class, () -> registry.publish(policy(1, 1, "main")));
        assertThrows(Registry.Conflict.class, () -> registry.publish(policy(0, 1, "")));
        assertThrows(Registry.Conflict.class, () -> registry.publish(policy(0, 1, "other")));
        assertThrows(Registry.Conflict.class, () -> registry.publish(
                new ResourcePolicy(0, 2, "main", List.of(), List.of(), List.of("main"))));
        assertThrows(IllegalArgumentException.class, () -> registry.publish(policy(0, 3, "main")));
        assertThrows(IllegalArgumentException.class, () -> registry.publish(
                new ResourcePolicy(0, 1, "alt", List.of("writer@1"), List.of(), List.of())));
        assertThrows(IllegalArgumentException.class, () -> registry.publish(
                new ResourcePolicy(0, 1, "alt", List.of(), TOOLS, List.of())));
        assertThrows(IllegalArgumentException.class, () -> registry.publish(
                new ResourcePolicy(0, 1, "alt", List.of(), List.of(), List.of("not-installed"))));
        var body = new ObjectMapper().valueToTree(original.policy());
        assertEquals(original.policy(), ResourcePolicy.parse(body));
        for (var value : List.of("{\"version\":0}", body.toString().replace("\"concurrency\":2", "\"concurrency\":1.5"),
                body.toString().replace("[]", "[null]"), body.toString().replace("[]", "[\"x\",\"x\"]")))
            assertThrows(IllegalArgumentException.class, () -> ResourcePolicy.parse(new ObjectMapper().readTree(value)));
        Files.createDirectory(dir.resolve("policy.json"));
        assertThrows(IOException.class, () -> registry.publish(policy(0, 1, "alt")));
        assertEquals(original, registry.snapshot());
    }

    private static Invocations.Request trial(String instance) {
        return new Invocations.Request(instance, "analyst", 1, 1, "test", UUID.randomUUID().toString(), null);
    }

    @Test
    void confirmedTrialsOnlyUseTheirOriginalModelAndReplayRemainsSafe(@TempDir Path dir) throws Exception {
        var models = new LinkedBlockingQueue<String>();
        var fixture = new Execution("local", "codebuddy-mock", (request, events) -> {
            models.add(request.model());
            events.accept(request.event("result", "output", "ok"));
            return 1;
        });
        var registry = new Registry(dir, fixture, MODELS);
        var direct = new Invocations(dir, fixture, registry);
        var original = trial(registry.snapshot().instanceId());
        try {
            assertEquals(202, direct.start(original).status());
            registry.publish(policy(0, 1, "alt"));
            assertEquals("main", models.poll(5, SECONDS));
            assertEquals(200, direct.start(original).status());
            assertThrows(Registry.Conflict.class, () -> direct.start(trial(original.instanceId())));
            assertEquals(202, direct.start(trial(registry.snapshot().instanceId())).status());
            assertEquals("alt", models.poll(5, SECONDS));
            assertEquals(2, direct.runs().size());
        } finally {
            direct.shutdown();
        }
    }

    private static Execution.Outcome hold(CountDownLatch entered, CountDownLatch finish) {
        entered.countDown();
        try {
            if (!finish.await(10, SECONDS)) fail("Held task did not exit");
            return new Execution.Outcome(1, "succeeded", "ok", null, null);
        } catch (InterruptedException ex) {
            throw new AssertionError("Running work was interrupted", ex);
        }
    }

    @Test
    void shrinkingDrainsInFlightWorkAndRaisingWakesTheExistingQueue(@TempDir Path dir) throws Exception {
        var registry = new Registry(dir, Execution.offline(), MODELS);
        var entered = new CountDownLatch(2);
        var releaseOne = new CountDownLatch(1);
        var releaseTwo = new CountDownLatch(1);
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            try {
                var first = pool.submit(() -> registry.dispatch(() -> hold(entered, releaseOne)));
                var second = pool.submit(() -> registry.dispatch(() -> hold(entered, releaseTwo)));
                assertTrue(entered.await(5, SECONDS));
                registry.publish(policy(0, 1, ""));
                var waiting = new CountDownLatch(1);
                var third = pool.submit(() -> {
                    waiting.countDown();
                    return registry.dispatch(() -> hold(entered, releaseOne));
                });
                assertTrue(waiting.await(5, SECONDS));
                releaseOne.countDown();
                assertEquals("succeeded", first.get(5, SECONDS).status());
                assertThrows(TimeoutException.class, () -> third.get(150, MILLISECONDS));
                registry.publish(policy(1, 2, ""));
                assertEquals("succeeded", third.get(5, SECONDS).status());
                releaseTwo.countDown();
                assertEquals("succeeded", second.get(5, SECONDS).status());
            } finally {
                releaseOne.countDown();
                releaseTwo.countDown();
            }
        }
    }
}
