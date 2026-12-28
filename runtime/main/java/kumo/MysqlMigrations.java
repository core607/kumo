package kumo;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.sql.*;
import java.util.*;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.FlywayException;
import org.flywaydb.core.api.exception.FlywayValidateException;

/** Owns schema changes. No HTTP listener, account creation or worker starts before this gate. */
final class MysqlMigrations {
    private static final String HISTORY = "flyway_schema_history";
    private static final String INITIAL = "V1__init_schema.sql";
    private static final String BASELINE = "Kumo V1";
    // Flyway can log connection details and SQL. Report only the phase and an error code.
    private static final Logger LOG = Logger.getLogger("org.flywaydb");

    static MysqlQueue.Connections prepare(Map<String,String> env, boolean standalone) throws IOException {
        String url = env.get("KUMO_JDBC_URL"), user = env.get("KUMO_MYSQL_USER"), password = env.get("KUMO_MYSQL_PASSWORD");
        String mode = env.getOrDefault("KUMO_MIGRATION_MODE", "auto");
        if (!Set.of("auto", "validate").contains(mode))
            throw new IOException("KUMO_MIGRATION_MODE must be auto or validate");
        if (!standalone && url == null && user == null && password == null && mode.equals("auto")) return null;
        if (url == null || !url.startsWith("jdbc:mysql://") || user == null || user.isBlank() || password == null || password.isEmpty())
            throw new IOException("Check KUMO_JDBC_URL, KUMO_MYSQL_USER and KUMO_MYSQL_PASSWORD");

        MysqlQueue.Connections connections = () -> DriverManager.getConnection(url, user, password);
        boolean migrate = standalone || mode.equals("auto");
        String phase = "connection";
        try (var db = connections.open(); var sql = db.createStatement()) {
            // Flyway locks its own migrations. Serialize the legacy check and baseline decision too.
            // This dedicated physical connection releases its named lock on close, even after DDL.
            phase = "migration lock";
            try (var rows = sql.executeQuery("SELECT GET_LOCK(SHA2(CONCAT('kumo.migration.', DATABASE()),256), 60)")) {
                if (!rows.next() || rows.getInt(1) != 1) throw new IOException("MySQL migration lock unavailable");
            }
            phase = "schema inspection";
            Set<String> names = new HashSet<>();
            try (var rows = sql.executeQuery("SHOW TABLES")) {
                while (rows.next()) names.add(rows.getString(1));
            }
            boolean managed = names.remove(HISTORY);
            if (!managed && !migrate) throw new IOException("Missing Flyway history. Run --migrate first");
            var initial = initialSchema();
            boolean legacy = !managed && !names.isEmpty();
            if (managed) checkHistory(sql, names, initial.keySet());
            if (legacy) checkLegacy(sql, names, initial);
            LOG.setLevel(Level.OFF);
            var flyway = Flyway.configure().dataSource(url, user, password)
                    .locations("classpath:db/migration").failOnMissingLocations(true).validateMigrationNaming(true)
                    .createSchemas(false).cleanDisabled(true).ignoreMigrationPatterns(new String[0])
                    .baselineVersion("1").baselineDescription(BASELINE).baselineOnMigrate(false).load();
            if (legacy) {
                phase = "legacy baseline";
                flyway.baseline();
            }
            if (migrate) {
                phase = "migration";
                try { flyway.migrate(); }
                catch (FlywayValidateException e) {
                    validate(flyway, phase);
                    throw e;
                }
            }
            phase = "validation";
            validate(flyway, phase);
            if (flyway.info().current() == null) throw new IOException("Missing Kumo schema version");
            return connections;
        } catch (SQLException e) {
            throw new IOException("MySQL " + phase + " failed (error " + e.getErrorCode() + ")");
        } catch (FlywayException e) {
            String code = String.valueOf(e.getErrorCode());
            for (Throwable c = e.getCause(); c != null; c = c.getCause()) {
                if (c instanceof SQLException sql) {
                    code = "MySQL error " + sql.getErrorCode();
                    break;
                }
            }
            throw new IOException("Flyway " + phase + " failed (" + code + "). Check migration history");
        }
    }

    private static void validate(Flyway flyway, String phase) throws IOException {
        var result = flyway.validateWithResult();
        if (result.validationSuccessful) return;
        var codes = new LinkedHashSet<String>();
        for (var problem : result.invalidMigrations) codes.add(problem.errorDetails.errorCode.toString());
        if (codes.isEmpty()) codes.add(result.errorDetails.errorCode.toString());
        throw new IOException("Flyway " + phase + " failed (" + String.join(", ", codes) + "). Check migration history");
    }

    // flyway_schema_history is a common table name. It is not proof of a Kumo installation.
    private static void checkHistory(Statement sql, Set<String> names, Set<String> required) throws SQLException, IOException {
        try (var rows = sql.executeQuery("SELECT version,type,script,success FROM flyway_schema_history ORDER BY installed_rank LIMIT 1")) {
            if (!rows.next()) {
                if (names.isEmpty()) return; // Interrupted after Flyway created an empty history.
            } else if ("1".equals(rows.getString(1)) && rows.getBoolean(4) && names.containsAll(required)) {
                var type = rows.getString(2);
                var script = rows.getString(3);
                if ("SQL".equals(type) && INITIAL.equals(script) || "BASELINE".equals(type) && BASELINE.equals(script)) return;
            }
            throw new IOException("Flyway history or tables do not match a Kumo installation");
        }
    }

    // V1 contains the canonical MySQL 8.4 SHOW CREATE output of the nine pre-Flyway tables.
    private static Map<String,String> initialSchema() throws IOException {
        try (var in = MysqlMigrations.class.getResourceAsStream("/db/migration/" + INITIAL)) {
            if (in == null) throw new IOException("Missing Kumo V1 SQL");
            var result = new LinkedHashMap<String,String>();
            for (var ddl : new String(in.readAllBytes(), StandardCharsets.UTF_8).replace("\r", "").split(";\\s*"))
                result.put(ddl.split("`", 3)[1], ddl);
            return result;
        }
    }

    // SHOW CREATE can repeat the table charset on columns after a dump + restore.
    // Normalize that spelling and live counters, retaining collations, keys and constraints.
    private static void checkLegacy(Statement sql, Set<String> names, Map<String,String> initial) throws SQLException, IOException {
        if (!names.equals(initial.keySet()))
            throw new IOException("Legacy schema does not match Kumo V1. No baseline created");
        for (String table : initial.keySet()) {
            try (var rows = sql.executeQuery("SHOW CREATE TABLE `" + table + "`")) {
                if (!rows.next() || !initial.get(table).equals(rows.getString(2)
                        .replace(" CHARACTER SET ascii COLLATE ascii_bin", " COLLATE ascii_bin")
                        .replaceFirst(" AUTO_INCREMENT=[0-9]+ ", " ")))
                    throw new IOException("Legacy Kumo table " + table + " differs from V1. No baseline created");
            }
        }
    }
}
