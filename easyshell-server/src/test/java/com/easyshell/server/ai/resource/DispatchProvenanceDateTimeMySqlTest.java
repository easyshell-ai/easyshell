package com.easyshell.server.ai.resource;

import com.easyshell.server.repository.WorkflowDispatchApprovalBindingRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.TimeZone;

import static org.assertj.core.api.Assertions.assertThat;

/** Real Connector/J DATETIME decoding across different JVM/connection zones. */
@EnabledIfEnvironmentVariable(named="EASYSHELL_RESOURCE_MYSQL_URL",matches="(?s).+")
class DispatchProvenanceDateTimeMySqlTest {
    @Test void dispatchEvidenceKeepsUtcWallClockWhenJvmAndConnectorZonesDiffer() throws Exception {
        var previous = TimeZone.getDefault();
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("Asia/Tokyo"));
            var source = new GuardedResourceMySqlDataSource();
            try (var connection = source.getConnection()) {
                source.requireGuardOnly(connection);
            }
            var jdbc = new JdbcTemplate(source);
            var bindings = new WorkflowDispatchApprovalBindingRepository(jdbc);
            new TransactionTemplate(new DataSourceTransactionManager(source)).executeWithoutResult(tx -> {
                // Use the public dispatch evidence reader with a microsecond-precision Connector/J fixture.
                jdbc.execute("""
                        CREATE TEMPORARY TABLE workflow_dispatch_approval_binding (
                            approval_id BIGINT PRIMARY KEY, dispatch_node_run_id VARCHAR(64), dispatch_attempt INT,
                            dispatch_user_id BIGINT, dispatch_script_hmac CHAR(64), dispatch_intent_hmac CHAR(64),
                            dispatch_targets TEXT, dispatch_timeout_sec INT, dispatch_consumed_at DATETIME(6),
                            dispatch_task_id VARCHAR(64), dispatch_script_type VARCHAR(16))
                        """);
                jdbc.update("""
                        INSERT INTO workflow_dispatch_approval_binding (approval_id, dispatch_consumed_at)
                        VALUES (1, '2026-11-16 06:53:11.850392'), (2, NULL)
                        """);
                var expected = LocalDateTime.parse("2026-11-16T06:53:11.850392");
                assertThat(bindings.find(1).orElseThrow().consumedAt()).isEqualTo(expected);
                assertThat(bindings.find(2).orElseThrow().consumedAt()).isNull();
                // The fixture must actually expose the prior zone conversion bug.
                var shifted = jdbc.queryForObject(
                        "SELECT dispatch_consumed_at FROM workflow_dispatch_approval_binding WHERE approval_id=1",
                        (rs, row) -> rs.getTimestamp(1).toLocalDateTime());
                assertThat(shifted).isNotEqualTo(expected);
            });
        } finally {
            TimeZone.setDefault(previous);
        }
    }
}
