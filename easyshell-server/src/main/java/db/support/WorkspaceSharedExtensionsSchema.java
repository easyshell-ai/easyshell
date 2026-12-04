package db.support;

import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.init.ScriptUtils;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.zip.CRC32;

public final class WorkspaceSharedExtensionsSchema {
    private static final ClassPathResource DDL = new ClassPathResource("db/final-schema/workspace-shared-extensions.sql");
    private static final String SCOPE = "CONSTRAINT chk_ai_knowledge_base_scope CHECK (scope IN ('SYSTEM','USER','SHARED'))";
    private static final String SCOPE_DROP = "DROP CONSTRAINT chk_ai_knowledge_base_scope";
    private static final String KNOWLEDGE = "ALTER TABLE ai_knowledge_base ";

    private WorkspaceSharedExtensionsSchema() { }

    public static int checksum() {
        try (var input = DDL.getInputStream()) {
            var crc = new CRC32();
            crc.update(input.readAllBytes());
            crc.update((KNOWLEDGE + SCOPE_DROP + ", ADD " + SCOPE).getBytes(StandardCharsets.UTF_8));
            return (int) crc.getValue();
        } catch (IOException unavailable) {
            throw new IllegalStateException("Workspace schema migration is unavailable", unavailable);
        }
    }

    public static void install(Connection connection) throws SQLException {
        ScriptUtils.executeSqlScript(connection, DDL);
        try (var statement = connection.createStatement()) {
            if ("H2".equals(connection.getMetaData().getDatabaseProductName())) {
                statement.execute(KNOWLEDGE + SCOPE_DROP);
                statement.execute(KNOWLEDGE + "ADD " + SCOPE);
            } else {
                statement.execute(KNOWLEDGE + SCOPE_DROP + ", ADD " + SCOPE);
            }
        }
    }
}
