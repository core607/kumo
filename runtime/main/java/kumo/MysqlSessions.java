package kumo;

import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.*;
import static java.nio.charset.StandardCharsets.UTF_8;

/** No session bearer value or password is stored in the session tables. */
final class MysqlSessions {
    private final MysqlState state;

    MysqlSessions(MysqlState state) { this.state = state; }

    private static byte[] digest(String value) {
        try { return MessageDigest.getInstance("SHA-256").digest(value.getBytes(UTF_8)); }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }

    private static PreparedStatement statement(MysqlState.Tx tx, String sql, Object... values) throws SQLException {
        var stmt = tx.db().prepareStatement(sql);
        stmt.setString(1, tx.installation());
        for (int i = 0; i < values.length; i++) stmt.setObject(i + 2, values[i]);
        return stmt;
    }

    private static void update(MysqlState.Tx tx, String sql, Object... values) throws SQLException {
        try (var stmt = statement(tx, sql, values)) { stmt.executeUpdate(); }
    }

    private static int count(MysqlState.Tx tx, String sql, Object... values) throws SQLException {
        try (var stmt = statement(tx, sql, values); var rs = stmt.executeQuery()) {
            rs.next();
            return rs.getInt(1);
        }
    }

    boolean admit(String username) throws IOException {
        byte[] user = digest(username);
        return state.transaction(tx -> {
            update(tx, "DELETE FROM ks_admin_attempt WHERE installation=? AND attempted<=UTC_TIMESTAMP(6)-INTERVAL 1 MINUTE");
            if (count(tx, "SELECT COUNT(*) FROM ks_admin_attempt WHERE installation=? AND account_digest=?", user) >= 10)
                return false;
            update(tx, "INSERT INTO ks_admin_attempt(installation,account_digest,attempted) VALUES (?,?,UTC_TIMESTAMP(6))", user);
            return true;
        });
    }

    Accounts.Identity identity(String cookie) throws IOException {
        if (cookie == null || !cookie.matches("[A-Za-z0-9_-]{43}")) return null;
        return state.transaction(tx -> {
            try (var stmt = statement(tx, """
                    SELECT username,user_version,role_version FROM ks_admin_session
                    WHERE installation=? AND digest=? AND expires>UTC_TIMESTAMP(6)
                    """, digest(cookie)); var rows = stmt.executeQuery()) {
                if (!rows.next()) return null;
                var principal = Accounts.sharedIdentity(tx, rows.getString(1));
                if (principal == null || principal.permissions().isEmpty() || principal.accountVersion() != rows.getInt(2)
                        || principal.roleVersion() != rows.getInt(3)) return null;
                return principal;
            }
        });
    }

    boolean issue(String prior, String cookie, Accounts.Identity principal, long lifetimeMillis) throws IOException {
        return state.transaction(tx -> {
            if (!principal.equals(Accounts.sharedIdentity(tx, principal.username()))) return false;
            update(tx, "DELETE FROM ks_admin_attempt WHERE installation=? AND account_digest=?", digest(principal.username()));
            if (prior != null) remove(tx, prior);
            update(tx, "DELETE FROM ks_admin_session WHERE installation=? AND expires<=UTC_TIMESTAMP(6)");
            if (count(tx, "SELECT COUNT(*) FROM ks_admin_session WHERE installation=?") >= 2048)
                update(tx, "DELETE FROM ks_admin_session WHERE installation=? ORDER BY expires,digest LIMIT 1");
            update(tx, """
                    INSERT INTO ks_admin_session(installation,digest,username,user_version,role_version,expires)
                    VALUES (?,?,?,?,?,TIMESTAMPADD(MICROSECOND,?,UTC_TIMESTAMP(6)))
                    """, digest(cookie), principal.username(), principal.accountVersion(), principal.roleVersion(),
                    lifetimeMillis * 1000L);
            return true;
        });
    }

    void logout(String cookie) throws IOException {
        if (cookie != null) state.transaction(tx -> {
            remove(tx, cookie);
            return null;
        });
    }

    private static void remove(MysqlState.Tx tx, String cookie) throws SQLException {
        update(tx, "DELETE FROM ks_admin_session WHERE installation=? AND digest=?", digest(cookie));
    }
}
