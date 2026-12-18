package db.previewmigration;

import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.init.ScriptUtils;

import java.util.zip.CRC32;

public class V1_2_52__ai_extensions extends BaseJavaMigration {
    private static final ClassPathResource SCRIPT = new ClassPathResource(
            "db/preview-sql/V1_2_82__ai_extensions.sql", V1_2_52__ai_extensions.class.getClassLoader());

    @Override
    public Integer getChecksum() {
        try (var input = SCRIPT.getInputStream()) {
            var checksum = new CRC32();
            checksum.update(input.readAllBytes());
            return (int) checksum.getValue();
        } catch (Exception failure) {
            throw new IllegalStateException("AI extensions migration is unavailable", failure);
        }
    }

    @Override
    public void migrate(Context context) {
        ScriptUtils.executeSqlScript(context.getConnection(), SCRIPT);
    }
}
