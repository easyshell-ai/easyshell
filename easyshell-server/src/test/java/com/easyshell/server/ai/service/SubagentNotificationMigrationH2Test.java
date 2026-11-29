package com.easyshell.server.ai.service;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SubagentNotificationMigrationH2Test {

    private static String url() {
        return "jdbc:h2:mem:subagent_notif_" + UUID.randomUUID().toString().replace("-", "")
                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1";
    }

    private static List<String> columns(Connection connection, String table) throws SQLException {
        List<String> cols = new ArrayList<>();
        try (ResultSet rs = connection.getMetaData().getColumns(null, null, table, null)) {
            while (rs.next()) cols.add(rs.getString("COLUMN_NAME").toLowerCase());
        }
        return cols;
    }

    @Test
    @DisplayName("legacy V1_2_57 and final V1_2_27 install identical ai_chat_subagent_notification schema and enforce terminal-only checks")
    void dualChainInstallsIdenticalSchemaAndEnforcesConstraints() throws Exception {
        String legacyUrl = url();
        String finalUrl = url();

        Flyway legacy = Flyway.configure().dataSource(legacyUrl, "sa", "")
                .locations("classpath:db/migration").load();
        legacy.migrate();

        Flyway finalChain = Flyway.configure().dataSource(finalUrl, "sa", "")
                .locations("classpath:db/finalmigration").load();
        finalChain.migrate();
        assertThat(finalChain.info().pending()).as("final migration chain must be fully applied").isEmpty();
        assertThat(finalChain.info().current()).isNotNull();

        try (Connection lConn = DriverManager.getConnection(legacyUrl, "sa", "");
             Connection fConn = DriverManager.getConnection(finalUrl, "sa", "")) {
            List<String> legacyCols = columns(lConn, "ai_chat_subagent_notification");
            List<String> finalCols = columns(fConn, "ai_chat_subagent_notification");
            assertThat(legacyCols).containsExactlyInAnyOrder(
                    "notification_id", "parent_session_id", "child_session_id", "child_run_id",
                    "user_id", "source_ip", "agent_name", "description",
                    "terminal_status", "result_body", "state", "queue_item_id",
                    "created_at", "delivered_at");
            assertThat(finalCols).containsExactlyElementsOf(legacyCols);

            try (var stmt = fConn.createStatement()) {
                stmt.execute("INSERT INTO ai_chat_subagent_notification "
                        + "(notification_id,parent_session_id,child_session_id,child_run_id,user_id,agent_name,description,terminal_status,result_body,state) "
                        + "VALUES ('n1','p1','c1','r1',1,'operations','desc','COMPLETED','ok','PENDING')");
                // Duplicate child_run_id rejected by uk_subagent_notif_child_run.
                assertThatThrownBy(() -> stmt.execute("INSERT INTO ai_chat_subagent_notification "
                        + "(notification_id,parent_session_id,child_session_id,child_run_id,user_id,agent_name,description,terminal_status,result_body,state) "
                        + "VALUES ('n2','p1','c1','r1',1,'operations','desc','COMPLETED','ok','PENDING')"))
                        .isInstanceOf(SQLException.class);
                // WAITING_INPUT and UNKNOWN rejected by ck_subagent_notif_status.
                assertThatThrownBy(() -> stmt.execute("INSERT INTO ai_chat_subagent_notification "
                        + "(notification_id,parent_session_id,child_session_id,child_run_id,user_id,agent_name,description,terminal_status,result_body,state) "
                        + "VALUES ('n3','p1','c2','r2',1,'operations','desc','WAITING_INPUT','wait','PENDING')"))
                        .isInstanceOf(SQLException.class);
                assertThatThrownBy(() -> stmt.execute("INSERT INTO ai_chat_subagent_notification "
                        + "(notification_id,parent_session_id,child_session_id,child_run_id,user_id,agent_name,description,terminal_status,result_body,state) "
                        + "VALUES ('n4','p1','c3','r3',1,'operations','desc','UNKNOWN','unk','PENDING')"))
                        .isInstanceOf(SQLException.class);
            }
        }
    }
}
