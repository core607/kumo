package kumo;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

class AccountsTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Set<String> GRANTS = Set.of("users.view", "users.create", "users.edit", "users.delete",
            "roles.view", "roles.create", "roles.edit", "roles.delete");
    private static final Set<String> VALID = Set.of("users.view", "users.create", "users.edit", "users.delete",
            "roles.view", "roles.create", "roles.edit", "roles.delete", "agents.view", "agents.edit");
    private final String seed = LocalAuthenticationProvider.randomToken();
    private final String password = LocalAuthenticationProvider.randomToken();
    @TempDir Path dir;
    private Accounts accounts;
    private Accounts.Identity admin;

    @BeforeEach void open() throws IOException {
        accounts = new Accounts(dir, seed);
        admin = accounts.identity(accounts.authenticate("admin", seed));
    }

    private JsonNode call(Accounts.Identity actor, String route, JsonNode body) throws IOException {
        return JSON.valueToTree(accounts.people(actor, route, body, List.of("module"), VALID));
    }

    private ObjectNode user(String username, String role, int version) {
        var node = JSON.createObjectNode().put("username", username).put("name", "小林").put("department", "研发")
                .put("role", role).put("enabled", true).put("version", version);
        return version == 0 ? node.put("password", password) : node;
    }

    private ObjectNode role(String id, String name, int version, String... permissions) {
        var node = JSON.createObjectNode().put("id", id).put("name", name).put("version", version);
        return node.set("permissions", JSON.valueToTree(permissions));
    }

    private static ObjectNode remove(String key, String value, int version) {
        return JSON.createObjectNode().put(key, value).put("version", version);
    }

    @Test void publicViewsOmitCredentialsAndRoleChangesReachExistingSessions() throws Exception {
        var role = call(admin, "/roles", role("", "查询", 0, "agents.view"));
        String id = role.required("id").asText();
        assertFalse(id.isBlank());
        var created = call(admin, "/users", user("lin", id, 0));
        var list = call(admin, "/users", null);
        assertEquals(created, list.get("users").get(1));
        assertEquals(1, list.get("users").get(0).get("version").asInt());
        assertEquals(2, list.get("roles").get(0).size());
        assertEquals("module", call(admin, "/roles", null).at("/modules/0").asText());
        for (String privateField : List.of("password", "hash", "salt", "iterations", seed, password))
            assertFalse(list.toString().contains(privateField));
        assertFalse(Files.readString(dir.resolve("accounts.json")).contains(password));
        var session = accounts.authenticate("lin", password);
        var actor = accounts.identity(session);
        assertTrue(actor.allows("agents.view"));
        var update = role(id, "用户查询", 1, "users.view");
        call(admin, "/roles", update);
        assertEquals(Set.of("users.view"), accounts.identity(session).permissions());
        assertThrows(SecurityException.class, () -> call(actor, "/users", null));
        assertThrows(Registry.Conflict.class, () -> call(admin, "/roles", update));
        var delete = remove("id", id, 2);
        assertThrows(Registry.Conflict.class, () -> call(admin, "/roles/delete", delete));
        call(admin, "/users", user("lin", "", 1));
        assertNull(accounts.identity(session));
        call(admin, "/roles/delete", delete);
        open();
        assertEquals(1, call(admin, "/roles", null).get("roles").size());
        assertTrue(accounts.identity(accounts.authenticate("lin", password)).permissions().isEmpty());
    }

    @Test void passwordResetDisableAndNameReuseNeverRestoreASessionOrStaleEdit() throws Exception {
        call(admin, "/users", user("u.1", "admin", 0));
        var initial = accounts.authenticate("u.1", password);
        assertTrue(accounts.identity(initial).allows("agents.edit"));
        String replacement = LocalAuthenticationProvider.randomToken();
        var updated = call(admin, "/users", user("u.1", "admin", 1).put("password", replacement));
        assertFalse(updated.has("password"));
        assertNull(accounts.identity(initial));
        assertNull(accounts.authenticate("u.1", password));
        var session = accounts.authenticate("u.1", replacement);
        assertNotNull(session);
        call(admin, "/users", user("u.1", "admin", 2).put("enabled", false));
        assertNull(accounts.authenticate("u.1", replacement));
        call(admin, "/users", user("u.1", "admin", 3));
        assertNull(accounts.identity(session));
        var last = accounts.authenticate("u.1", replacement);
        assertNotNull(last);
        var delete = remove("username", "u.1", 4);
        call(admin, "/users/delete", delete);
        open();
        call(admin, "/users", user("u.1", "", 0));
        assertNull(accounts.identity(last));
        open();
        assertNull(accounts.authenticate("u.1", replacement));
        assertTrue(accounts.authenticate("u.1", password).version() > 4);
        assertThrows(Registry.Conflict.class, () -> call(admin, "/users/delete", delete));
        assertThrows(Registry.Conflict.class, () -> call(admin, "/users", user("u.1", "admin", 1)));
    }

    @Test void delegatedManagerCannotTakeOverPeersWithOtherGrantsOrChangeOwnRole() throws Exception {
        String assigned = call(admin, "/roles", role("", "管理", 0, GRANTS.toArray(String[]::new))).get("id").asText();
        String other = call(admin, "/roles", role("", "运行", 0, "agents.view")).get("id").asText();
        call(admin, "/users", user("mgr", assigned, 0));
        call(admin, "/users", user("ops", other, 0));
        var actor = accounts.identity(accounts.authenticate("mgr", password));
        for (String id : List.of("admin", assigned, other)) {
            assertThrows(SecurityException.class, () -> call(actor, "/roles", role(id, "调整", 1, "users.view")));
            assertThrows(SecurityException.class, () -> call(actor, "/roles/delete", remove("id", id, 1)));
            if (!id.equals(assigned))
                assertThrows(SecurityException.class, () -> call(actor, "/users", user("new", id, 0)));
        }
        for (String target : List.of("admin", "mgr", "ops")) {
            assertThrows(SecurityException.class, () -> call(actor, "/users", user(target, "", 1).put("password", password)));
            assertThrows(SecurityException.class, () -> call(actor, "/users/delete", remove("username", target, 1)));
        }
        assertThrows(SecurityException.class, () -> call(actor, "/users", user("mgr", assigned, 1).put("enabled", false)));
        assertThrows(SecurityException.class, () -> call(actor, "/roles", role("", "超限", 0, "agents.view")));
        assertThrows(SecurityException.class, () -> call(admin, "/users", user("admin", "", 1)));
        assertThrows(SecurityException.class, () -> call(admin, "/roles", role("admin", "根", 1)));
        String lower = call(actor, "/roles", role("", "查询", 0, "users.view")).get("id").asText();
        call(actor, "/users", user("helper", lower, 0));
        assertEquals(Set.of("users.view"), accounts.identity(accounts.authenticate("helper", password)).permissions());
    }

    @Test void invalidFieldsDoNotChangeTheDirectory() throws Exception {
        var before = Files.readString(dir.resolve("accounts.json"));
        for (var request : List.of(role("", "错", 0, "*"), role("", "错", 0, "unknown.view"),
                role("", "错", 0, "agents.edit"), role("", "错", 0, "users.view", "users.view"),
                role("", "错", 0).put("version", "0"), role("chosen", "错", 0)))
            assertThrows(IllegalArgumentException.class, () -> call(admin, "/roles", request));
        var missing = user("lin", "", 0);
        missing.remove("password");
        for (var request : List.of(missing, user("1lin", "", 0), user("lin", "", 0).put("name", " "),
                user("lin", "", 0).put("enabled", "true"), user("lin", "", 0).put("password", "short"),
                user("lin", "", 0).put("password", false), user("lin", "", 0).put("department", "line\nbreak"),
                user("lin", "", 0).put("privileged", true), user("lin", "", 0).put("version", 0.5)))
            assertThrows(IllegalArgumentException.class, () -> call(admin, "/users", request));
        assertThrows(Registry.Conflict.class, () -> call(admin, "/users", user("lin", "removed", 0)));
        assertTrue(before.equals(Files.readString(dir.resolve("accounts.json"))));
    }

    @Test void oldDirectoryUpgradesAndConcurrentEditsRequireFreshVersions() throws Exception {
        Path file = dir.resolve("accounts.json");
        var legacy = (ObjectNode) JSON.readTree(file.toFile());
        legacy.remove("retiredVersion");
        JSON.writeValue(file.toFile(), legacy);
        open();
        var created = call(admin, "/users", user("lin", "", 0));
        assertEquals(1, created.get("version").asInt());
        var barrier = new CyclicBarrier(2);
        Callable<Boolean> edit = () -> {
            barrier.await();
            try {
                call(admin, "/users", user("lin", "", 1).put("name", "更新"));
                return true;
            } catch (Registry.Conflict expected) {
                return false;
            }
        };
        try (var pool = Executors.newFixedThreadPool(2)) {
            var results = pool.invokeAll(List.of(edit, edit));
            assertNotEquals(results.getFirst().get(), results.getLast().get());
        }
        open();
        assertEquals(2, accounts.authenticate("lin", password).version());
    }

    @Test void failedWriteDoesNotInvalidateSessionsOrPublishNewData() throws Exception {
        call(admin, "/users", user("lin", "admin", 0));
        var session = accounts.authenticate("lin", password);
        Path file = dir.resolve("accounts.json");
        Files.move(file, dir.resolve("stored.json"));
        Files.createDirectory(file);
        assertThrows(IOException.class, () -> call(admin, "/users", user("lin", "", 1)));
        assertTrue(accounts.identity(session).allows("users.view"));
        assertEquals("admin", call(admin, "/users", null).at("/users/1/role").asText());
    }
}
