package db.finalmigration;

import db.support.WorkflowRunAdmissionSchema;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

public class V1_2_69__workflow_run_admission extends BaseJavaMigration {
    @Override
    public Integer getChecksum() { return WorkflowRunAdmissionSchema.checksum(); }

    @Override
    public void migrate(Context context) throws Exception {
        WorkflowRunAdmissionSchema.install(context.getConnection());
    }
}
