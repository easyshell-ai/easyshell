package db.support;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.zip.CRC32;

public final class HostFactsCapacitySchema {
    private static final String TABLE = "ALTER TABLE host_facts_section ";
    private static final String CAPACITY_CHECK = """
            ck_host_facts_section_capacity_code
            CHECK (section_code IN ('OS', 'PACKAGES', 'SERVICES', 'CONTAINERS', 'CAPACITY'))
            """;
    private static final String MYSQL = TABLE + "DROP CHECK ck_host_facts_section_code, ADD CONSTRAINT " + CAPACITY_CHECK;
    private static final String H2_ADD = TABLE + "ADD CONSTRAINT IF NOT EXISTS " + CAPACITY_CHECK;
    private static final String H2_DROP = TABLE + "DROP CONSTRAINT IF EXISTS ck_host_facts_section_code";

    private HostFactsCapacitySchema() {}

    public static void install(Connection connection) throws SQLException {
        var database = connection.getMetaData().getDatabaseProductName();
        try (var statement = connection.createStatement()) {
            if ("MySQL".equalsIgnoreCase(database)) {
                statement.execute(MYSQL);
            } else if ("H2".equalsIgnoreCase(database)) {
                statement.execute(H2_ADD);
                statement.execute(H2_DROP);
            } else {
                throw new SQLException("Unsupported classification facts database: " + database);
            }
        }
    }

    public static int checksum() {
        var crc = new CRC32();
        crc.update((MYSQL + H2_ADD + H2_DROP).getBytes(StandardCharsets.UTF_8));
        return (int) crc.getValue();
    }
}
