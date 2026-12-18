package db.support;

import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.jdbc.datasource.init.ScriptUtils;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.zip.CRC32;

public final class WorkspaceSharedExtensionsSchema {
    private static final ClassPathResource DDL = new ClassPathResource(
            "db/final-schema/workspace-shared-extensions.sql", WorkspaceSharedExtensionsSchema.class.getClassLoader());
    private static final String SCOPE = "CONSTRAINT chk_ai_knowledge_base_scope CHECK (scope IN ('SYSTEM','USER','SHARED'))";
    private static final String SCOPE_DROP = "DROP CONSTRAINT chk_ai_knowledge_base_scope";
    private static final String KNOWLEDGE = "ALTER TABLE ai_knowledge_base ";
    private static final String SHARE_BASES = "UPDATE ai_knowledge_base SET scope='SHARED' WHERE scope='USER'";
    private static final String REMOVE_AGENT_SCOPE = "DROP TABLE ai_knowledge_base_agent";
    private static final String REMOVE_PREVIEW_GRANTS = "DROP TABLE IF EXISTS ai_extension_grant";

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
        expandKnowledgeScope(connection);
    }

    public static int sharedChecksum() {
        var crc = new CRC32();
        crc.update(sharedDdl());
        crc.update(String.join("\n", KNOWLEDGE + SCOPE_DROP + ", ADD " + SCOPE,
                SHARE_BASES, REMOVE_AGENT_SCOPE, REMOVE_PREVIEW_GRANTS).getBytes(StandardCharsets.UTF_8));
        return (int) crc.getValue();
    }

    private static byte[] sharedDdl() {
        try (var input = DDL.getInputStream()) {
            // Keep the original bytes available to validate preview 1.2.55. Its grant
            // table is deliberately absent from the release DDL.
            String sql = new String(input.readAllBytes(), StandardCharsets.UTF_8);
            int start = sql.indexOf("-- Account grants are still used by document Skills;");
            int end = sql.indexOf("CREATE TABLE ai_mcp_tool_grant", start);
            if (start < 0 || end <= start) throw new IllegalStateException("Preview grant DDL not found");
            return (sql.substring(0, start) + sql.substring(end)).getBytes(StandardCharsets.UTF_8);
        } catch (IOException unavailable) {
            throw new IllegalStateException("Workspace schema migration is unavailable", unavailable);
        }
    }

    public static void installShared(Connection connection, boolean upgradedPreview) throws SQLException {
        if (!upgradedPreview) {
            ScriptUtils.executeSqlScript(connection, new ByteArrayResource(sharedDdl()));
            expandKnowledgeScope(connection);
        }
        try (var statement = connection.createStatement()) {
            statement.executeUpdate(SHARE_BASES);
            statement.execute(REMOVE_AGENT_SCOPE);
            if (upgradedPreview) statement.execute(REMOVE_PREVIEW_GRANTS);
        }
    }

    private static void expandKnowledgeScope(Connection connection) throws SQLException {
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
