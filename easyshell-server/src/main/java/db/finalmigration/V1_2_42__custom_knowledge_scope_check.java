package db.finalmigration;

import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

import java.nio.charset.StandardCharsets;
import java.util.zip.CRC32;

/** Aligns the final migration chain with the SQL migration's base-scope constraint. */
public class V1_2_42__custom_knowledge_scope_check extends BaseJavaMigration {
    private static final String SQL =
            "ALTER TABLE ai_knowledge_base ADD CONSTRAINT chk_ai_knowledge_base_scope "
                    + "CHECK (scope IN ('SYSTEM','USER'))";

    @Override public Integer getChecksum() {
        CRC32 crc = new CRC32();
        crc.update(SQL.getBytes(StandardCharsets.UTF_8));
        return (int) crc.getValue();
    }

    @Override public void migrate(Context context) throws Exception {
        try (var statement = context.getConnection().createStatement()) {
            statement.execute(SQL);
        }
    }
}
