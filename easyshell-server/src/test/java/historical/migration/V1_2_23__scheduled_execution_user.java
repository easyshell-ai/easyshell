package historical.migration;

import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;
import java.sql.Connection;
import java.sql.SQLException;

/** Legacy scheduled tables are created by Hibernate after Flyway on empty installs. */
public class V1_2_23__scheduled_execution_user extends BaseJavaMigration {
    @Override public void migrate(Context context) throws Exception { migrateExisting(context.getConnection()); }

    public static void migrateExisting(Connection connection) throws SQLException {
        boolean exists;
        try(var statement=connection.prepareStatement("SELECT COUNT(*) FROM information_schema.tables "
                +"WHERE LOWER(table_schema)=LOWER(SCHEMA()) AND LOWER(table_name)='ai_scheduled_task'");
            var result=statement.executeQuery()) { result.next();exists=result.getInt(1)==1; }
        migrateReports(connection);
        if(!exists) return;
        boolean column;
        try(var statement=connection.prepareStatement("SELECT COUNT(*) FROM information_schema.columns "
                +"WHERE LOWER(table_schema)=LOWER(SCHEMA()) AND LOWER(table_name)='ai_scheduled_task' "
                +"AND LOWER(column_name)='execution_user_id'");var result=statement.executeQuery()) {
            result.next();column=result.getInt(1)==1;
        }
        try(var statement=connection.createStatement()) {
            if(!column) statement.executeUpdate("ALTER TABLE ai_scheduled_task ADD COLUMN execution_user_id BIGINT NULL");
            statement.executeUpdate("UPDATE ai_scheduled_task SET execution_user_id=created_by WHERE execution_user_id IS NULL");
        }
    }

    private static void migrateReports(Connection connection) throws SQLException {
        try(var statement=connection.prepareStatement("SELECT COUNT(*) FROM information_schema.tables WHERE "
                +"LOWER(table_schema)=LOWER(SCHEMA()) AND LOWER(table_name)='ai_inspect_report'");var result=statement.executeQuery()) {
            result.next();if(result.getInt(1)!=1) return;
        }
        for(String column:new String[]{"pending_task_id","execution_task_id","postprocess_state","postprocess_config_json"}) {
            try(var statement=connection.prepareStatement("SELECT COUNT(*) FROM information_schema.columns WHERE "
                    +"LOWER(table_schema)=LOWER(SCHEMA()) AND LOWER(table_name)='ai_inspect_report' AND LOWER(column_name)=?")) {
                statement.setString(1,column);
                try(var result=statement.executeQuery()) {
                    result.next();if(result.getInt(1)==0) try(var alter=connection.createStatement()) {
                        alter.executeUpdate("ALTER TABLE ai_inspect_report ADD COLUMN "+column
                                +(column.equals("postprocess_config_json") ? " TEXT NULL"
                                : column.equals("postprocess_state") ? " VARCHAR(32) NULL" : " VARCHAR(64) NULL"));
                    }
                }
            }
        }
    }
}
