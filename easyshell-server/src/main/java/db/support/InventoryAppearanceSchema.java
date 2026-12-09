package db.support;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.zip.CRC32;

public final class InventoryAppearanceSchema {
    private static final List<String> DDL = List.of(
            "ALTER TABLE agent ADD COLUMN appearance_icon VARCHAR(16) NULL",
            "ALTER TABLE agent ADD COLUMN appearance_color VARCHAR(16) NULL",
            "ALTER TABLE agent ADD COLUMN appearance_initialized BOOLEAN NOT NULL DEFAULT FALSE",
            "ALTER TABLE host_credential ADD COLUMN appearance_icon VARCHAR(16) NULL",
            "ALTER TABLE host_credential ADD COLUMN appearance_color VARCHAR(16) NULL",
            "ALTER TABLE cluster ADD COLUMN appearance_icon VARCHAR(16) NULL",
            "ALTER TABLE cluster ADD COLUMN appearance_color VARCHAR(16) NULL");

    private InventoryAppearanceSchema() {}

    public static void install(Connection connection) throws SQLException {
        try (var statement = connection.createStatement()) {
            for (String ddl : DDL) {
                String[] parts = ddl.split(" ");
                if (!JdbcSchemaSupport.columnExists(connection, parts[2], parts[5])) statement.execute(ddl);
            }
        }
    }

    public static int checksum() {
        var checksum = new CRC32();
        for (String ddl : DDL) checksum.update((ddl + "\n").getBytes(StandardCharsets.UTF_8));
        return (int) checksum.getValue();
    }
}
