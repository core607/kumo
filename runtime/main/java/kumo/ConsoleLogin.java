package kumo;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpExchange;
import java.io.IOException;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.Semaphore;

/** Server-side sessions are confined to the management API. Browser cookies never authorize business calls. */
final class ConsoleLogin {
    private static final long LIFETIME = Duration.ofHours(8).toMillis();
    private record Session(Accounts.Identity principal, long expires) {}
    private final Map<String, Session> sessions = new LinkedHashMap<>();
    private final Semaphore hashing = new Semaphore(4);
    private final Map<String, Deque<Long>> attempts = new HashMap<>();
    private final String attributes;
    final Accounts accounts;

    ConsoleLogin(Accounts accounts, IngressAccess ingress) {
        this.accounts = accounts;
        String prefix = ingress == null ? "" : ingress.address().substring(ingress.origin().length(),
                ingress.address().length() - 1);
        attributes = "; Path=" + prefix + ConsoleApi.ROOT + "; HttpOnly; SameSite=Strict"
                + (ingress == null ? "" : "; Secure");
    }

    private static String cookie(HttpExchange exchange) {
        // Browsers share a host's cookies across ports. Keep simultaneous local deployments distinct.
        var host = exchange.getRequestHeaders().getFirst("Host");
        int colon = host.lastIndexOf(':');
        return "KumoAdmin" + (colon < 0 ? "" : "_" + host.substring(colon + 1));
    }

    private static String token(HttpExchange exchange) {
        String prefix = cookie(exchange) + "=";
        String result = null;
        for (var header : exchange.getRequestHeaders().getOrDefault("Cookie", List.of())) {
            for (var part : header.split(";")) {
                var item = part.strip();
                if (item.startsWith(prefix)) {
                    if (result != null) return null;
                    result = item.substring(prefix.length());
                }
            }
        }
        return result;
    }

    synchronized Accounts.Identity identity(HttpExchange exchange) throws IOException {
        var id = token(exchange);
        if (accounts.sessions != null) return accounts.sessions.identity(id);
        var session = sessions.get(id);
        if (session == null) return null;
        if (session.expires <= System.currentTimeMillis() || accounts.current(session.principal) == null) {
            sessions.remove(id);
            return null;
        }
        return session.principal;
    }

    // Only publish a session once the login audit was saved, with the exact verified identity.
    synchronized Demo.Reply issue(HttpExchange exchange, Accounts.Identity principal) throws IOException {
        if (principal.permissions().isEmpty()) return unauthorized();
        String key = LocalAuthenticationProvider.randomToken();
        if (accounts.sessions != null) {
            if (!accounts.sessions.issue(token(exchange), key, principal, LIFETIME)) return unauthorized();
        } else {
            if (accounts.current(principal) == null) return unauthorized();
            long now = System.currentTimeMillis();
            sessions.remove(token(exchange));
            sessions.values().removeIf(s -> s.expires <= now);
            if (sessions.size() >= 2048) sessions.remove(sessions.keySet().iterator().next());
            sessions.put(key, new Session(principal, now + LIFETIME));
        }
        exchange.getResponseHeaders().add("Set-Cookie", cookie(exchange) + "=" + key + attributes);
        return new Demo.Reply(200, principal);
    }

    private synchronized Demo.Reply logout(HttpExchange exchange) throws IOException {
        if (accounts.sessions != null) accounts.sessions.logout(token(exchange));
        else sessions.remove(token(exchange));
        exchange.getResponseHeaders().add("Set-Cookie", cookie(exchange) + "=; Max-Age=0" + attributes);
        return new Demo.Reply(200, Map.of("ok", true));
    }

    private synchronized boolean admit(String username) throws IOException {
        if (accounts.sessions != null) return accounts.sessions.admit(username);
        long now = System.currentTimeMillis();
        long cutoff = now - 60_000;
        attempts.values().removeIf(times -> times.peekLast() <= cutoff);
        if (attempts.size() >= 1024 && !attempts.containsKey(username)) return false;
        var times = attempts.computeIfAbsent(username, ignored -> new ArrayDeque<>());
        while (!times.isEmpty() && times.peekFirst() <= cutoff) times.removeFirst();
        if (times.size() >= 10) return false;
        times.addLast(now);
        return true;
    }

    static Demo.Reply unauthorized() { return new Demo.Reply(401, Map.of("error", "请登录 Kumo 管理后台")); }

    Demo.Reply post(HttpExchange exchange, String route, JsonNode body) throws IOException {
        if (route.equals("/auth/logout")) return logout(exchange);
        var current = identity(exchange);
        boolean change = route.equals("/auth/password");
        if (change && current == null) return unauthorized();
        if (!change && !route.equals("/auth/login")) return new Demo.Reply(404, Map.of("error", "未找到操作"));
        String user = change ? current.username() : body.path("username").textValue();
        String secret = body.path(change ? "currentPassword" : "password").textValue();
        if (user == null || user.isBlank() || user.length() > 64 || secret == null || body.size() != 2)
            return new Demo.Reply(400, Map.of("error", "请检查账号和密码"));
        if (!admit(user) || !hashing.tryAcquire())
            return new Demo.Reply(429, Map.of("error", "请求过于频繁，请稍后再试"));
        try {
            if (change) {
                try {
                    accounts.changePassword(current, secret, body.path("newPassword").textValue());
                } catch (IllegalArgumentException e) {
                    return new Demo.Reply(400, Map.of("error", e.getMessage()));
                }
                synchronized (this) { sessions.values().removeIf(s -> s.principal.equals(current)); }
                return logout(exchange);
            }
            var account = accounts.authenticate(user, secret);
            var principal = accounts.identity(account);
            if (principal == null) return new Demo.Reply(401, Map.of("error", "账号或密码错误，或账号已停用"));
            if (principal.permissions().isEmpty()) return new Demo.Reply(403, Map.of("error", "请联系管理员分配权限"));
            synchronized (this) { attempts.remove(user); }
            return new Demo.Reply(200, principal);
        } finally {
            hashing.release();
        }
    }
}
