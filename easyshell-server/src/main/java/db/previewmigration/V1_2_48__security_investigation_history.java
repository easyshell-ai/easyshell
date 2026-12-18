package db.previewmigration;

import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.init.ScriptUtils;

public class V1_2_48__security_investigation_history extends BaseJavaMigration {
    @Override
    public void migrate(Context context) {
        ScriptUtils.executeSqlScript(context.getConnection(), new ClassPathResource(
                "db/preview-sql/V1_2_79__security_investigation_history.sql",
                V1_2_48__security_investigation_history.class.getClassLoader()));
    }
}
