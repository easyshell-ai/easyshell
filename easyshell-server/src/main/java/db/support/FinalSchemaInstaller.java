package db.support;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.sql.*;

/** Explicit opt-in build artifact, not a Spring bean and never an application startup hook.
 * Flyway owns ordering/history; do not call this twice or against an intermediate development DB. */
public final class FinalSchemaInstaller {
    private static final java.util.List<String> FINAL_RESOURCES = java.util.List.of(
            "/db/final-schema/platform.sql", "/db/final-schema/provision-send.sql", "/db/final-schema/chat.sql");
    private FinalSchemaInstaller() {}
    /** Candidate Java migration checksums include the SQL they install. Guard changes still
     * require a new migration after release, just like any Java migration implementation. */
    public static int resourceChecksum(boolean baseline) {
        var crc = new java.util.zip.CRC32();
        var resources = baseline ? java.util.List.of("/db/migration/V1_1_2__released_schema.sql") : FINAL_RESOURCES;
        for (String resource : resources) {
            try (var in = FinalSchemaInstaller.class.getResourceAsStream(resource)) {
                if (in == null) throw new IOException("Missing schema resource: " + resource);
                crc.update(resource.getBytes(StandardCharsets.UTF_8));
                crc.update(in.readAllBytes());
            } catch (IOException failure) { throw new IllegalStateException("Cannot checksum final schema", failure); }
        }
        return (int) crc.getValue();
    }
    public static void installReleasedBaseline(Connection c) throws SQLException, IOException {
        executeResource(c, "/db/migration/V1_1_2__released_schema.sql");
    }
    public static void installFinal(Connection c) throws SQLException, IOException {
        String dialect = c.getMetaData().getDatabaseProductName();
        if (!dialect.equals("H2") && !dialect.equals("MySQL")) throw new SQLException("FINAL_SCHEMA_DIALECT", "45000");
        // Refuse development protocols before any DDL; their archive conversion is separate.
        try (var s = c.createStatement(); var r = s.executeQuery("SELECT table_name FROM information_schema.tables WHERE table_schema=SCHEMA()")) {
            while (r.next()) if (r.getString(1).toLowerCase(java.util.Locale.ROOT).startsWith("ai_team_"))
                throw new SQLException("FINAL_SCHEMA_REQUIRES_RELEASED_BASELINE", "45000");
        }
        for (String resource : FINAL_RESOURCES) executeResource(c, resource);
        SendLedgerGuardSupport.install(c);
        ResourceToolGuardSupport.install(c);
    }
    public static void executeResource(Connection c, String resource) throws IOException, SQLException {
        String text;
        try (var in = FinalSchemaInstaller.class.getResourceAsStream(resource)) {
            if (in == null) throw new IOException("Missing schema resource: " + resource);
            text = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        // These controlled resources contain simple DDL/DML only, no routines or quoted semicolons.
        text = text.replaceAll("(?m)^\\s*--[^\\r\\n]*", "");
        for (String statement : text.split(";")) if (!statement.isBlank())
            try (var s = c.createStatement()) { s.execute(statement); }
    }
}
