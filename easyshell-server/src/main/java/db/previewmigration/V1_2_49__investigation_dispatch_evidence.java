package db.previewmigration;

import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.init.ScriptUtils;

import java.io.IOException;
import java.util.zip.CRC32;

public class V1_2_49__investigation_dispatch_evidence extends BaseJavaMigration {
    private static final ClassPathResource SCRIPT = new ClassPathResource(
            "db/preview-sql/V1_2_80__investigation_dispatch_evidence.sql",
            V1_2_49__investigation_dispatch_evidence.class.getClassLoader());

    @Override public Integer getChecksum() {
        try (var input = SCRIPT.getInputStream()) {
            var checksum = new CRC32();
            checksum.update(input.readAllBytes());
            return (int) checksum.getValue();
        } catch (IOException unavailable) {
            throw new IllegalStateException("Investigation evidence migration is unavailable", unavailable);
        }
    }

    @Override public void migrate(Context context) {
        ScriptUtils.executeSqlScript(context.getConnection(), SCRIPT);
    }
}
