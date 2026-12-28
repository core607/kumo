package kumo;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.*;
import kumo.LocalAuthenticationProvider.Password;

final class Accounts {
    private static final String DIRECTORY = "auth.accounts";
    private static final ObjectMapper JSON = new ObjectMapper();
    record Identity(String username, String name, Set<String> permissions,
                    @JsonIgnore int accountVersion, @JsonIgnore int roleVersion) {
        boolean allows(String action) {
            return permissions.contains("*") || permissions.contains(action);
        }
    }
    record Account(String username, String name, String department, String role,
                   boolean enabled, int version, Password password) {}
    record Role(String id, String name, Set<String> permissions, int version) {
        Role { permissions = Set.copyOf(permissions); }
    }
    // A recreated username must not accept an edit prepared for a deleted account.
    record State(Map<String, Account> users, Map<String, Role> roles, int retiredVersion) {}
    private record UserView(String username, String name, String department, String role, boolean enabled, int version) {
        UserView(Account a) { this(a.username, a.name, a.department, a.role, a.enabled, a.version); }
    }
    private final Path file, initial;
    private volatile State state;
    private final AuthenticationProvider local;
    private final MysqlState database;
    final MysqlSessions sessions;
    private long revision;

    Accounts(Path data, String configured) throws IOException {
        this(data, configured, null);
    }

    Accounts(Path data, String configured, MysqlState database) throws IOException {
        this.database = database;
        file = data.resolve("accounts.json");
        initial = data.resolve("admin-initial-password");
        if (database != null) {
            sessions = new MysqlSessions(database);
            var directory = database.read(DIRECTORY);
            if (directory.version() == 0) {
                if (configured == null || configured.isBlank())
                    throw new IllegalArgumentException("Set KUMO_ADMIN_PASSWORD for the first database initialization");
                byte[] seed = JSON.writeValueAsBytes(initial(configured));
                directory = database.transaction(tx -> {
                    var latest = tx.read(DIRECTORY);
                    return latest.version() == 0 ? tx.write(DIRECTORY, 0, seed) : latest;
                });
            }
            load(directory);
        } else {
            sessions = null;
            loadLocal(data, configured);
        }
        var root = state.users.get("admin");
        if (root == null || !root.enabled || !"admin".equals(root.role) || root.password == null)
            throw new IOException("Invalid account directory");
        if (database == null && root.version > 1) discardInitialPassword();
        local = new LocalAuthenticationProvider(key -> {
            var account = state.users.get(key);
            return account == null ? null : account.password;
        }, root.password);
    }

    private static State initial(String seed) {
        var admin = new Account("admin", "管理员", "", "admin", true, 1, Password.create(seed));
        return new State(Map.of("admin", admin), Map.of("admin", new Role("admin", "超级管理员", Set.of("*"), 1)), 0);
    }

    private void loadLocal(Path data, String configured) throws IOException {
        if (Files.notExists(file)) {
            String seed = configured;
            if (seed == null || seed.isEmpty()) {
                seed = LocalAuthenticationProvider.randomToken();
                // Use createTempFile's private permissions even when the process umask is permissive.
                Path temp = Files.createTempFile(data, ".admin-", ".tmp");
                try {
                    Files.writeString(temp, seed + "\n");
                    Files.move(temp, initial, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } finally {
                    Files.deleteIfExists(temp);
                }
            } else {
                Files.deleteIfExists(initial);
            }
            save(initial(seed));
        } else {
            state = JSON.readValue(file.toFile(), State.class);
        }
    }

    private static State decode(MysqlState.Value value) throws IOException {
        if (value.version() == 0) throw new IOException("Account directory unavailable");
        try { return JSON.readValue(value.bytes(), State.class); }
        catch (IOException bad) { throw new IOException("Invalid account directory"); }
    }

    private void load(MysqlState.Value value) throws IOException {
        if (value.version() == revision && state != null) return;
        state = decode(value);
        revision = value.version();
    }

    private synchronized void refresh() {
        if (database == null) return;
        try { load(database.read(DIRECTORY)); }
        catch (IOException unavailable) { throw new Registry.Conflict("账号目录暂不可用"); }
    }

    static Identity sharedIdentity(MysqlState.Tx tx, String username) throws IOException, java.sql.SQLException {
        var snapshot = decode(tx.read(DIRECTORY));
        return identity(snapshot, snapshot.users.get(username));
    }

    private void save(State value) throws IOException {
        if (database == null) Registry.save(file, value);
        else revision = database.write(DIRECTORY, revision, JSON.writeValueAsBytes(value)).version();
        state = value;
    }

    private void discardInitialPassword() {
        try {
            Files.deleteIfExists(initial);
        } catch (IOException e) {
            System.err.println("Could not remove obsolete initial password file. Will retry on startup.");
        }
    }

    Account authenticate(String username, String password) {
        refresh();
        var before = state.users.get(username);
        if (local.authenticate(username, password) == null || before == null || !before.enabled) return null;
        refresh();
        return before.equals(state.users.get(username)) ? before : null;
    }

    Identity identity(Account account) {
        refresh();
        return identity(state, account);
    }

    private static Identity identity(State snapshot, Account account) {
        if (account == null || !account.enabled || !account.equals(snapshot.users.get(account.username))) return null;
        Role role = snapshot.roles.get(account.role);
        return new Identity(account.username, account.name, role == null ? Set.of() : role.permissions,
                account.version, role == null ? 0 : role.version);
    }

    Account current(Identity principal) {
        if (principal == null) return null;
        refresh();
        var snapshot = state;
        var account = snapshot.users.get(principal.username);
        return principal.equals(identity(snapshot, account)) ? account : null;
    }

    void changePassword(Identity principal, String current, String replacement) throws IOException {
        var account = current(principal);
        if (account == null) throw new SecurityException();
        if (!account.equals(authenticate(account.username, current)))
            throw new IllegalArgumentException("当前密码不正确");
        if (current.equals(replacement)) throw new IllegalArgumentException("新密码须与当前密码不同");
        var password = Password.create(replacement);
        synchronized (this) {
            if (!account.equals(current(principal))) throw new Registry.Conflict("账号已更新，请重新登录");
            var users = new TreeMap<>(state.users);
            users.put(account.username, new Account(account.username, account.name, account.department, account.role,
                    true, account.version + 1, password));
            save(new State(Map.copyOf(users), state.roles, state.retiredVersion));
            if (database == null && "admin".equals(account.username)) discardInitialPassword();
        }
    }

    boolean known(String username) { refresh(); return state.users.containsKey(username); }

    Object auditValue(String path, String key) {
        refresh();
        var snapshot = state;
        if (path.startsWith("/roles")) return snapshot.roles.get(key);
        var user = snapshot.users.get(key);
        return user == null ? null : new UserView(user);
    }

    synchronized Object people(Identity actor, String route, JsonNode body, List<?> modules,
                               Set<String> validPermissions) throws IOException {
        if (current(actor) == null) throw new SecurityException();
        boolean users = switch (route) {
            case "/users", "/users/delete" -> true;
            case "/roles", "/roles/delete" -> false;
            default -> throw new IllegalArgumentException();
        };
        boolean delete = route.endsWith("/delete");
        if (body == null) {
            if (delete) throw new IllegalArgumentException();
            var roles = new TreeMap<>(state.roles).values();
            if (!users) return Map.of("roles", roles, "modules", modules);
            return Map.of("users", new TreeMap<>(state.users).values().stream().map(UserView::new).toList(),
                    "roles", roles.stream().map(r -> Map.of("id", r.id, "name", r.name)).toList());
        }
        var version = body.path("version");
        if (!body.isObject() || !version.isInt() || version.intValue() < 0 || (delete && body.size() != 2))
            throw new IllegalArgumentException("请检查版本及提交字段");
        return users ? user(actor, body, version.intValue(), delete)
                : role(actor, body, version.intValue(), delete, validPermissions);
    }

    private static String text(JsonNode body, String field, int max) {
        var value = body.path(field);
        if (!value.isTextual() || value.textValue().length() > max ||
                value.textValue().chars().anyMatch(Character::isISOControl))
            throw new IllegalArgumentException("请检查字段 " + field);
        return value.textValue();
    }

    private static String name(JsonNode body) {
        String value = text(body, "name", 60).strip();
        if (value.isEmpty()) throw new IllegalArgumentException("名称不能为空");
        return value;
    }

    private static void check(int requested, int actual, boolean delete) {
        if (requested != actual || (delete && actual == 0))
            throw new Registry.Conflict("记录已更新，请刷新后重新编辑");
    }

    private static void requireSubset(Identity actor, Set<String> permissions) {
        if (!permissions.stream().allMatch(actor::allows)) throw new SecurityException();
    }

    private void checkRole(Identity actor, String id) {
        if (id.isEmpty()) return;
        Role role = state.roles.get(id);
        if (role == null) throw new Registry.Conflict("角色不存在，请刷新后重新选择");
        requireSubset(actor, role.permissions);
    }

    private Object user(Identity actor, JsonNode body, int version, boolean delete) throws IOException {
        String username = text(body, "username", 64);
        if (!username.matches("[A-Za-z][A-Za-z0-9_.-]{0,63}")) throw new IllegalArgumentException("账号格式不正确");
        boolean self = actor.username.equals(username);
        if ("admin".equals(username) || (self && (delete || body.has("password")))) throw new SecurityException();
        Account old = state.users.get(username);
        if (old != null) checkRole(actor, old.role);
        check(version, old == null ? 0 : old.version, delete);
        var users = new TreeMap<>(state.users);
        if (delete) {
            users.remove(username);
            save(new State(Map.copyOf(users), state.roles, Math.max(state.retiredVersion, version)));
            return Map.of("username", username);
        }
        boolean reset = body.has("password");
        if (body.size() != (reset ? 7 : 6) || !body.path("enabled").isBoolean() || (old == null && !reset))
            throw new IllegalArgumentException("请检查用户字段，新增用户须填写密码");
        String name = name(body), department = text(body, "department", 120).strip(), role = text(body, "role", 64);
        boolean enabled = body.get("enabled").booleanValue();
        if (self && (!enabled || !role.equals(old.role))) throw new SecurityException();
        checkRole(actor, role);
        Password password = reset ? Password.create(body.get("password").textValue()) : old.password;
        var next = new Account(username, name, department, role, enabled,
                (old == null ? state.retiredVersion : version) + 1, password);
        users.put(username, next);
        save(new State(Map.copyOf(users), state.roles, state.retiredVersion));
        return new UserView(next);
    }

    private Object role(Identity actor, JsonNode body, int version, boolean delete,
                        Set<String> valid) throws IOException {
        String id = text(body, "id", 64);
        if ("admin".equals(id) || (!id.isEmpty() && id.equals(state.users.get(actor.username).role)))
            throw new SecurityException();
        Role old = state.roles.get(id);
        if (old != null) requireSubset(actor, old.permissions);
        check(version, old == null ? 0 : old.version, delete);
        var roles = new TreeMap<>(state.roles);
        if (delete) {
            if (state.users.values().stream().anyMatch(a -> id.equals(a.role)))
                throw new Registry.Conflict("仍有用户使用此角色，请先调整分配");
            roles.remove(id);
            save(new State(state.users, Map.copyOf(roles), state.retiredVersion));
            return Map.of("id", id);
        }
        if (body.size() != 4 || !body.path("permissions").isArray() || (old == null && !id.isEmpty()))
            throw new IllegalArgumentException("请检查角色字段");
        String name = name(body);
        if (roles.values().stream().anyMatch(r -> !r.id.equals(id) && r.name.equalsIgnoreCase(name)))
            throw new Registry.Conflict("角色名称已存在");
        var permissions = new TreeSet<String>();
        for (var item : body.get("permissions")) {
            String p = item.textValue();
            if (p == null || p.lastIndexOf('.') < 1 || !valid.contains(p) || !permissions.add(p))
                throw new IllegalArgumentException("权限无效或重复");
        }
        requireSubset(actor, permissions);
        for (String p : permissions)
            if (!permissions.contains(p.substring(0, p.lastIndexOf('.')) + ".view"))
                throw new IllegalArgumentException("操作权限需要对应页面的查看权限");
        var next = new Role(old == null ? UUID.randomUUID().toString() : id, name, permissions, version + 1);
        roles.put(next.id, next);
        save(new State(state.users, Map.copyOf(roles), state.retiredVersion));
        return next;
    }
}
