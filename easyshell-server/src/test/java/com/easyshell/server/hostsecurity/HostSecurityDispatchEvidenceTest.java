package com.easyshell.server.hostsecurity;

import com.easyshell.server.ai.tool.scope.ScopedOperationCallStore;
import com.easyshell.server.hostsecurity.service.HostSecurityDispatchEvidence;
import com.easyshell.server.support.TemplateH2Database;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.fail;

class HostSecurityDispatchEvidenceTest {
    @Test
    void committedReceiptSurvivesRunReplacementAndFailedAcceptanceRollsBack() {
        var source = new DriverManagerDataSource(
                TemplateH2Database.newUrl(";MODE=MySQL;DATABASE_TO_LOWER=TRUE"), "sa", "");
        var jdbc = new JdbcTemplate(source);
        jdbc.update("INSERT INTO host_security_scan(id,scan_type,actor_user_id,ai_session_id,active_session_id,"
                        + "submission_key_digest,request_digest,status,request_snapshot_json,ai_run_id) "
                        + "VALUES(11,'MANUAL',7,'session-1','session-1',?,?,'RUNNING','{}','run-1')",
                "a".repeat(64), "b".repeat(64));
        var receipts = new HostSecurityDispatchEvidence(jdbc);
        var calls = new ScopedOperationCallStore(jdbc, new DataSourceTransactionManager(source));

        calls.execute("accepted-invocation", "accepted-intent", () -> {
            assertThat(receipts.boundRun("wrong-run", "session-1", 7L)).isNull();
            assertThat(receipts.boundRun("run-1", "session-1", 8L)).isNull();
            var binding = receipts.boundRun("run-1", "session-1", 7L);
            assertThat(binding).isEqualTo(new HostSecurityDispatchEvidence.RunBinding(11L, "run-1", "session-1", 7L));
            receipts.append(binding, "accepted-invocation", "task-1", false);
            assertThat(receipts.tasks(11L, "session-1", 7L, null)).isEmpty();
            return "accepted fixture";
        }, denied -> fail("fixture never requests confirmation"));

        assertThatThrownBy(() -> calls.execute("rolled-back-invocation", "rolled-back-intent", () -> {
            var binding = receipts.boundRun("run-1", "session-1", 7L);
            receipts.append(binding, "rolled-back-invocation", "task-2", false);
            throw new IllegalStateException("fixture rollback");
        }, denied -> fail("fixture never requests confirmation"))).hasMessage("fixture rollback");

        jdbc.update("UPDATE host_security_scan SET ai_run_id='run-2' WHERE id=11");
        var freshReader = new HostSecurityDispatchEvidence(new JdbcTemplate(source));
        assertThat(freshReader.tasks(11L, "session-1", 7L, null))
                .containsExactly(new HostSecurityDispatchEvidence.TaskBinding("task-1", false));
        assertThat(freshReader.tasks(11L, "session-1", 7L, "task-2")).isEmpty();
        assertThat(freshReader.tasks(11L, "session-1", 8L, "task-1")).isEmpty();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM host_security_dispatch_evidence", Integer.class)).isEqualTo(1);
    }
}
