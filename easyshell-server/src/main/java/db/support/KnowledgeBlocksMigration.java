package db.support;

import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.zip.CRC32;

/** No document parsing or model calls on the Flyway startup lock. */
public abstract class KnowledgeBlocksMigration extends BaseJavaMigration {
    private static final List<String> DDL = List.of("""
            CREATE TABLE ai_knowledge_document (
                entry_id VARCHAR(64) NOT NULL PRIMARY KEY,
                entry_version BIGINT NOT NULL,
                split_mode VARCHAR(16) NOT NULL,
                heading_level INT NOT NULL,
                split_delimiter VARCHAR(32) NULL,
                parser_version INT NOT NULL,
                rule_hash CHAR(64) NOT NULL,
                block_count INT NOT NULL,
                operated_by BIGINT NULL,
                index_error VARCHAR(64) NULL,
                retry_after_ms BIGINT NULL,
                CONSTRAINT fk_knowledge_document_entry FOREIGN KEY(entry_id)
                    REFERENCES ai_knowledge_entry(id) ON DELETE CASCADE
            )
            """, """
            CREATE TABLE ai_knowledge_block (
                entry_id VARCHAR(64) NOT NULL,
                entry_version BIGINT NOT NULL,
                rule_hash CHAR(64) NOT NULL,
                block_no INT NOT NULL,
                heading VARCHAR(255) NOT NULL,
                document_heading VARCHAR(255) NOT NULL,
                first_line INT NOT NULL,
                last_line INT NOT NULL,
                block_hash CHAR(64) NOT NULL,
                search_body MEDIUMTEXT NOT NULL,
                PRIMARY KEY(entry_id,entry_version,rule_hash,block_no),
                CONSTRAINT fk_knowledge_block_document FOREIGN KEY(entry_id)
                    REFERENCES ai_knowledge_document(entry_id) ON DELETE CASCADE
            )
            """);

    @Override
    public Integer getChecksum() {
        var crc = new CRC32();
        for (String sql : DDL) crc.update(sql.getBytes(StandardCharsets.UTF_8));
        return (int) crc.getValue();
    }

    @Override
    public void migrate(Context context) throws Exception {
        try (var statement = context.getConnection().createStatement()) {
            for (String sql : DDL) statement.execute(sql);
        }
    }
}
