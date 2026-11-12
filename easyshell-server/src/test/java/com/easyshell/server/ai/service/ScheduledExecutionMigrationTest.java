package com.easyshell.server.ai.service;

import historical.migration.V1_2_23__scheduled_execution_user;
import org.junit.jupiter.api.Test;
import java.sql.DriverManager;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;

class ScheduledExecutionMigrationTest {
    @Test void emptyInstallDefersLegacyTableToHibernate() throws Exception {
        try(var connection=DriverManager.getConnection("jdbc:h2:mem:"+UUID.randomUUID()+";MODE=MySQL","sa","")) {
            assertDoesNotThrow(()->V1_2_23__scheduled_execution_user.migrateExisting(connection));
        }
    }
    @Test void upgradeBackfillsWithoutChangingCreatorAndPreservesExplicitRebinding() throws Exception {
        try(var connection=DriverManager.getConnection("jdbc:h2:mem:"+UUID.randomUUID()+";MODE=MySQL","sa","")) {
            try(var statement=connection.createStatement()) {
                statement.execute("CREATE TABLE ai_scheduled_task(id BIGINT,created_by BIGINT)");
                statement.execute("INSERT INTO ai_scheduled_task VALUES(1,7),(2,8)");
                statement.execute("CREATE TABLE ai_inspect_report(id BIGINT)");
                V1_2_23__scheduled_execution_user.migrateExisting(connection);
                statement.execute("UPDATE ai_scheduled_task SET execution_user_id=9 WHERE id=1");
                V1_2_23__scheduled_execution_user.migrateExisting(connection);
                try(var rows=statement.executeQuery("SELECT created_by,execution_user_id FROM ai_scheduled_task ORDER BY id")) {
                    assertTrue(rows.next());assertEquals(7,rows.getLong(1));assertEquals(9,rows.getLong(2));
                    assertTrue(rows.next());assertEquals(8,rows.getLong(1));assertEquals(8,rows.getLong(2));
                }
                statement.execute("INSERT INTO ai_inspect_report(id,pending_task_id,execution_task_id,postprocess_state) VALUES(1,'pending','real','pending')");
            }
        }
    }
}
