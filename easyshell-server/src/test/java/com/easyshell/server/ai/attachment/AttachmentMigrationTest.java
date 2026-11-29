package com.easyshell.server.ai.attachment;

import org.junit.jupiter.api.Test;
import java.sql.DriverManager;
import java.nio.file.Files;
import java.nio.file.Path;
import static org.assertj.core.api.Assertions.*;

class AttachmentMigrationTest {
    @Test void attachmentOnlyMigrationCreatesMetadataAndBindingConstraints() throws Exception {
        String sql = Files.readString(Path.of("src/main/resources/db/migration/V1_2_22__chat_attachments.sql"));
        try (var connection = DriverManager.getConnection("jdbc:h2:mem:attachment_migration;MODE=MySQL")) {
            try (var statement = connection.createStatement()) {
                statement.execute(sql);
                statement.execute("INSERT INTO ai_chat_attachment (id,original_name,media_type,size_bytes,uploader_user_id,extracted_text,created_at) "
                        + "VALUES ('opaque','a.txt','text/plain',5,1,'hello',CURRENT_TIMESTAMP)");
                assertThatThrownBy(() -> statement.execute("UPDATE ai_chat_attachment SET size_bytes=0"))
                        .isInstanceOf(java.sql.SQLException.class);
                assertThatThrownBy(() -> statement.execute("UPDATE ai_chat_attachment SET message_id=1"))
                        .isInstanceOf(java.sql.SQLException.class);
                statement.execute("UPDATE ai_chat_attachment SET session_id='s',message_id=1");
            }
            try (var tables = connection.getMetaData().getTables(null, "PUBLIC", "%", new String[]{"TABLE"})) {
                assertThat(tables.next()).isTrue();
                assertThat(tables.getString("TABLE_NAME")).isEqualToIgnoringCase("ai_chat_attachment");
                assertThat(tables.next()).isFalse();
            }
        }
    }
}
