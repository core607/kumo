package kumo;

import com.sun.net.httpserver.HttpExchange;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.List;
import java.util.Map;

/** One trusted HTTPS origin and one shared reviewer identity, not per-user authorization. */
final class IngressAccess {
    private final String authority;
    private final String prefix;
    private final byte[] credential;

    private IngressAccess(String authority, String prefix, String password) {
        this.authority = authority;
        this.prefix = prefix;
        credential = Base64.getEncoder().encode(("kumo:" + password).getBytes(StandardCharsets.UTF_8));
    }

    static IngressAccess from(Map<String, String> env) {
        String url = env.get("KUMO_PUBLIC_URL");
        String password = env.get("KUMO_ACCESS_PASSWORD");
        if (url == null && password == null) return null;
        if (url == null || password == null || password.isBlank() || password.chars().anyMatch(Character::isISOControl))
            throw new IllegalArgumentException("Set KUMO_PUBLIC_URL and KUMO_ACCESS_PASSWORD together");
        URI uri;
        try {
            uri = URI.create(url);
        } catch (IllegalArgumentException malformed) {
            throw new IllegalArgumentException("Invalid KUMO_PUBLIC_URL");
        }
        if (!"https".equals(uri.getScheme()) || uri.getHost() == null || uri.getRawUserInfo() != null
                || uri.getPort() == 0 || uri.getPort() > 65535 || uri.getRawAuthority().endsWith(":")
                || uri.getRawQuery() != null || uri.getRawFragment() != null
                || !uri.getRawPath().matches("(/[A-Za-z0-9_-]+)*/?"))
            throw new IllegalArgumentException("Expected an HTTPS origin with an optional path in KUMO_PUBLIC_URL");
        String port = uri.getPort() < 0 || uri.getPort() == 443 ? "" : ":" + uri.getPort();
        return new IngressAccess(uri.getHost().toLowerCase(java.util.Locale.ROOT) + port,
                uri.getPath().replaceFirst("/$", ""), password);
    }

    String origin() {
        return "https://" + authority;
    }

    String address() {
        return origin() + prefix + "/";
    }

    /** Return the application-relative path, or finish the request before any state is read. */
    String route(HttpExchange exchange) throws IOException {
        var headers = exchange.getRequestHeaders();
        var response = exchange.getResponseHeaders();
        var uri = exchange.getRequestURI();
        String path = uri.getRawPath();
        if (!List.of(authority).equals(headers.get("Host"))
                || !List.of("https").equals(headers.get("X-Forwarded-Proto"))) {
            exchange.sendResponseHeaders(403, -1);
            return null;
        }
        // Challenge only inside the mount, so the browser scopes Basic credentials to /prefix/.
        if (path.equals(prefix) && exchange.getRequestMethod().equals("GET")) {
            response.set("Location", prefix + "/" + (uri.getRawQuery() == null ? "" : "?" + uri.getRawQuery()));
            exchange.sendResponseHeaders(308, -1);
            return null;
        }
        if (!path.startsWith(prefix + "/") || !path.equals(uri.getPath())) {
            exchange.sendResponseHeaders(404, -1);
            return null;
        }
        String auth = headers.getFirst("Authorization");
        if (auth == null || headers.get("Authorization").size() != 1
                || !auth.regionMatches(true, 0, "Basic ", 0, 6)
                || !MessageDigest.isEqual(credential, auth.substring(6).getBytes(StandardCharsets.US_ASCII))) {
            response.set("WWW-Authenticate", "Basic realm=\"Kumo\", charset=\"UTF-8\"");
            exchange.sendResponseHeaders(401, -1);
            return null;
        }
        return path.substring(prefix.length());
    }
}
