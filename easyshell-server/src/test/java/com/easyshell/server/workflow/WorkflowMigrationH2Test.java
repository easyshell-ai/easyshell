package com.easyshell.server.workflow;

import com.easyshell.server.config.WorkflowSchemaConsistencyChecker;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationInfo;
import org.flywaydb.core.api.MigrationVersion;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.core.io.support.ResourcePatternResolver;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;

import javax.sql.DataSource;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNoException;

/**
 * Verify Flyway migrations on H2 in MySQL mode (design §5.4, C-16).
 *
 * <p>Run the real scripts and check all six workflow tables, their columns, keys,
 * and indexes. Each version in flyway_schema_history must have a script in
 * db/migration (F3-3). The original workflow baseline must not ALTER or DROP any
 * of the 22 legacy tables (MF-6 / MF-7). Flyway validation must pass for
 * validate-on-migrate, and the startup entity-to-DDL checker must report no
 * violations against the migrated database.</p>
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ActiveProfiles("test")
@TestPropertySource(properties = {"spring.jpa.show-sql=false", "logging.level.org.hibernate.SQL=warn"})
@DisplayName("Flyway 迁移 — H2(MODE=MySQL) 上建出六张工作流表")
class WorkflowMigrationH2Test {

    /** Flyway-managed workflow JPA tables. */
    private static final Set<String> WORKFLOW_TABLES = Set.of(
            "workflow", "workflow_version", "workflow_run", "workflow_node_run", "workflow_approval",
            "workflow_dispatch_approval_binding");

    /** The 22 legacy tables that the workflow baseline migrations must not alter. */
    private static final Set<String> LEGACY_TABLES = Set.of(
            "agent", "agent_definitions", "agent_tag", "ai_chat_message", "ai_chat_session",
            "ai_inspect_report", "ai_iteration_message", "ai_scheduled_task", "ai_session_summary",
            "ai_sop_template", "audit_log", "cluster", "cluster_agent", "host_credential",
            "host_software_inventory", "job", "metric_snapshot", "script", "system_config",
            "sys_user", "tag", "task");

    /** Unique constraints by table, constraint name, and column set (design §5.2). */
    private static final Map<String, Map<String, List<String>>> EXPECTED_UNIQUE_KEY_COLUMNS = Map.of(
            "workflow_version", Map.of("uk_wv_workflow_version", List.of("WORKFLOW_ID", "VERSION")),
            "workflow_run", Map.of("uk_wfr_idem", List.of("STARTED_BY", "IDEMPOTENCY_KEY")),
            "workflow_node_run", Map.of("uk_node_run", List.of("RUN_ID", "NODE_KEY", "ATTEMPT")));

    /** Indexes by table, index name, and column set (design §5.2). */
    private static final Map<String, Map<String, List<String>>> EXPECTED_INDEX_COLUMNS = Map.of(
            "workflow", Map.of(
                    "idx_wf_category", List.of("CATEGORY"),
                    "idx_wf_status_visibility", List.of("STATUS", "VISIBILITY"),
                    "idx_wf_created_by", List.of("CREATED_BY")),
            "workflow_run", Map.of(
                    "idx_wfr_workflow", List.of("WORKFLOW_ID"),
                    "idx_wfr_status", List.of("STATUS"),
                    "idx_wfr_started_at", List.of("STARTED_AT"),
                    "idx_wfr_owner_heartbeat", List.of("OWNER_INSTANCE", "HEARTBEAT_AT")),
            "workflow_node_run", Map.of(
                    "idx_wnr_run", List.of("RUN_ID"),
                    "idx_wnr_status", List.of("STATUS"),
                    "idx_wnr_task", List.of("TASK_ID")),
            "workflow_approval", Map.of(
                    "idx_appr_run", List.of("RUN_ID"),
                    "idx_appr_status", List.of("STATUS"),
                    "idx_appr_expires", List.of("EXPIRES_AT")));

    @Autowired
    private DataSource dataSource;

    @Autowired
    private Flyway flyway;

    @Test
    @DisplayName("六张工作流表存在，字段逐列对齐（列名 + 可空性）")
    void migration_createsWorkflowTablesWithDesignedColumns() throws SQLException {
        Map<String, Map<String, Boolean>> actual = readColumns();
        assertThat(actual.keySet()).containsAll(WORKFLOW_TABLES);

        Map<String, Map<String, Boolean>> expected = new LinkedHashMap<>();
        expected.put("workflow", cols(
                entry("id", false), entry("name", false), entry("description", true),
                entry("category", true), entry("status", false), entry("visibility", false),
                entry("source", true), entry("created_by", false), entry("current_version_id", true),
                entry("run_count", false), entry("success_count", false), entry("last_run_at", true),
                entry("created_at", true), entry("updated_at", true)));
        expected.put("workflow_version", cols(
                entry("id", false), entry("workflow_id", false), entry("version", false),
                entry("base_version", false), entry("definition_json", false),
                entry("definition_sha256", false), entry("changelog", true), entry("is_valid", false),
                entry("estimated_risk", true), entry("published_at", true), entry("published_by", true),
                entry("created_at", true), entry("updated_at", true)));
        expected.put("workflow_run", cols(
                entry("id", false), entry("workflow_id", false), entry("version_id", false),
                entry("version_no", false), entry("trigger_type", false), entry("status", false),
                entry("input_json", true), entry("output_json", true), entry("error_message", true),
                entry("variables_json", true), entry("variables_truncated", false),
                entry("current_nodes", true), entry("cancel_requested", false),
                entry("owner_instance", true), entry("heartbeat_at", true),
                entry("idempotency_key", true), entry("risk_snapshot_json", true),
                entry("started_by", true), entry("started_at", true), entry("finished_at", true),
                entry("duration_ms", true), entry("created_at", true), entry("updated_at", true)));
        expected.put("workflow_node_run", cols(
                entry("id", false), entry("run_id", false), entry("node_key", false),
                entry("node_type", false), entry("attempt", false), entry("status", false),
                entry("input_json", true), entry("output_json", true), entry("output_sha256", true),
                entry("preview_sha256", true), entry("raw_params", true), entry("artifact_ids", true),
                entry("error_message", true), entry("error_code", true), entry("warning_message", true),
                entry("agent_versions", true), entry("cancel_delivered", false),
                entry("task_id", true), entry("approval_id", true), entry("started_at", true),
                entry("finished_at", true), entry("duration_ms", true),
                entry("created_at", true), entry("updated_at", true)));
        expected.put("workflow_approval", cols(
                entry("id", false), entry("run_id", false), entry("node_key", false),
                entry("node_type", false), entry("title", false), entry("detail_json", true),
                entry("risk_level", true), entry("risk_matches", true), entry("status", false),
                entry("approver_role", false), entry("decided_by", true), entry("decided_at", true),
                entry("decision_comment", true), entry("expires_at", true), entry("version", false),
                entry("created_at", true), entry("updated_at", true)));
        expected.put("workflow_dispatch_approval_binding", cols(
                entry("approval_id", false), entry("dispatch_script_type", false), entry("dispatch_node_run_id", false),
                entry("dispatch_attempt", false), entry("dispatch_user_id", false),
                entry("dispatch_script_hmac", false), entry("dispatch_intent_hmac", false),
                entry("dispatch_targets", false), entry("dispatch_timeout_sec", false),
                entry("dispatch_consumed_at", true), entry("dispatch_task_id", true)));

        assertThat(expected.keySet()).containsExactlyInAnyOrderElementsOf(WORKFLOW_TABLES);
        for (Map.Entry<String, Map<String, Boolean>> table : expected.entrySet()) {
            assertThat(actual.get(table.getKey()))
                    .as("表 %s 的列集合与可空性", table.getKey())
                    .containsExactlyInAnyOrderEntriesOf(table.getValue());
        }
    }

    @Test
    @DisplayName("每张工作流表主键列与实体契约一致")
    void migration_createsExpectedPrimaryKeys() throws SQLException {
        try (Connection connection = dataSource.getConnection()) {
            for (String table : WORKFLOW_TABLES) {
                List<String> columns = new ArrayList<>();
                try (ResultSet rs = connection.getMetaData().getPrimaryKeys(null, null, table.toUpperCase(Locale.ROOT))) {
                    while (rs.next()) {
                        int position = rs.getShort("KEY_SEQ");
                        while (columns.size() < position) columns.add(null);
                        columns.set(position - 1, rs.getString("COLUMN_NAME").toLowerCase(Locale.ROOT));
                    }
                }
                assertThat(columns).as("表 %s 的主键", table)
                        .containsExactly(table.equals("workflow_dispatch_approval_binding") ? "approval_id" : "id");
            }
        }
    }

    @Test
    @DisplayName("唯一键与索引按设计 §5.2 建齐（uk_node_run / uk_wfr_idem / uk_wv_workflow_version + idx_*）")
    void migration_createsUniqueKeysAndIndexes() throws SQLException {
        try (Connection connection = dataSource.getConnection()) {
            DatabaseMetaData meta = connection.getMetaData();
            for (String table : WORKFLOW_TABLES) {
                Map<String, List<String>> indexes = readIndexColumns(meta, table);
                // Assert unique constraints by column set. H2 renames the backing index, for example uk_node_run to UK_NODE_RUN_INDEX_E.
                // MySQL retains the original name; the column set is stable across dialects.
                for (Map.Entry<String, List<String>> uniqueKey : EXPECTED_UNIQUE_KEY_COLUMNS
                        .getOrDefault(table, Map.of()).entrySet()) {
                    assertThat(indexes)
                            .as("表 %s 缺少唯一键 %s", table, uniqueKey.getKey())
                            .containsValue(uniqueKey.getValue());
                }
                for (Map.Entry<String, List<String>> index : EXPECTED_INDEX_COLUMNS
                        .getOrDefault(table, Map.of()).entrySet()) {
                    assertThat(indexes)
                            .as("表 %s 缺少索引 %s", table, index.getKey())
                            .containsValue(index.getValue());
                }
            }
        }
    }

    @Test
    @DisplayName("flyway_schema_history 每个 version 可追溯 SQL 资源或 Java migration 类（F3-③）")
    void schemaHistory_versionsResolveToScriptFiles() throws Exception {
        MigrationInfo[] applied = flyway.info().applied();
        assertThat(java.util.Arrays.stream(applied)
                .filter(info -> info.getType() == org.flywaydb.core.api.CoreMigrationType.SQL))
                .hasSize(scriptFileNames().size());
        assertThat(flyway.info().pending()).as("the classpath must not contain unapplied migrations").isEmpty();
        assertThat(java.util.Arrays.stream(applied)
                .filter(info -> info.getType() == org.flywaydb.core.api.CoreMigrationType.JDBC))
                     .extracting(info -> info.getVersion().getVersion()).containsExactly(
                             "1.2.4.1", "1.2.5.1", "1.2.6.1", "1.2.7.1", "1.2.8.1", "1.2.11.1", "1.2.12", "1.2.13",
                             "1.2.14.1", "1.2.16.1", "1.2.17", "1.2.17.1", "1.2.18.1", "1.2.19", "1.2.23", "1.2.25",
                             "1.2.30", "1.2.31", "1.2.32", "1.2.33", "1.2.34", "1.2.35", "1.2.36", "1.2.37", "1.2.38",
                             "1.2.39", "1.2.40", "1.2.41", "1.2.42", "1.2.43", "1.2.64", "1.2.85", "1.2.86", "1.2.87",
                              "1.2.88", "1.2.89", "1.2.90", "1.2.91", "1.2.92", "1.2.93", "1.2.94", "1.2.95", "1.2.97",
                              "1.2.98", "1.2.99", "1.2.100", "1.2.101", "1.2.102", "1.2.103", "1.2.104",
                              "1.2.105", "1.2.106", "1.2.107", "1.2.108", "1.2.109", "1.2.110", "1.2.111", "1.2.112",
                              "1.2.113", "1.2.114", "1.2.115", "1.2.116", "1.2.117", "1.2.118", "1.2.119", "1.2.120",
                              "1.2.121", "1.2.122", "1.2.123", "1.2.124", "1.2.127", "1.2.128", "1.2.129", "1.2.130", "1.2.131",
                              "1.2.132", "1.2.133");
        MigrationVersion latest = java.util.Arrays.stream(applied)
                .map(MigrationInfo::getVersion)
                .filter(Objects::nonNull)
                .max(MigrationVersion::compareTo)
                .orElseThrow();
        assertThat(flyway.info().current().getVersion())
                .as("Flyway current version must be the latest applied migration")
                .isEqualTo(latest);
        List<String> appliedVersions = new ArrayList<>();
        for (MigrationInfo info : flyway.info().applied()) {
            if (info.getVersion() == null) continue;
            appliedVersions.add(info.getVersion().getVersion());
        }
        assertThat(appliedVersions).contains("1.2.0");

        List<String> scriptNames = scriptFileNames();
        assertThat(scriptNames).anyMatch(name -> name.startsWith("V1_2_0__"));
        for (MigrationInfo info : flyway.info().applied()) {
            if (info.getVersion() == null) continue;
            String version = info.getVersion().getVersion();
            String prefix = "V" + version.replace('.', '_') + "__";
            if (info.getType() == org.flywaydb.core.api.CoreMigrationType.JDBC) {
                Class<?> migrationClass = Class.forName(info.getScript());
                assertThat(org.flywaydb.core.api.migration.JavaMigration.class.isAssignableFrom(migrationClass)).isTrue();
                assertThat(migrationClass.getSimpleName()).startsWith(prefix);
                var migration = (org.flywaydb.core.api.migration.JavaMigration) migrationClass.getDeclaredConstructor().newInstance();
                assertThat(migration.getVersion()).isEqualTo(info.getVersion());
                assertThat(migration.getDescription()).isEqualTo(info.getDescription());
                assertThat(migrationClass.getResource("/" + migrationClass.getName().replace('.', '/') + ".class")).isNotNull();
            } else {
                assertThat(info.getType()).isEqualTo(org.flywaydb.core.api.CoreMigrationType.SQL);
                assertThat(scriptNames)
                        .as("已 applied 的 version %s 必须保留对应 SQL 资源", version)
                        .contains(info.getScript())
                        .anyMatch(name -> name.startsWith(prefix));
            }
        }
    }

    @Test
    @DisplayName("迁移脚本零 ALTER / 零 DROP，且不 CREATE 任何存量表（MF-6 / MF-7）")
    void migrationScripts_neverTouchLegacyTables() throws Exception {
        for (Resource script : migrationScripts()) {
            if ("V1_1_2__released_schema.sql".equals(script.getFilename())) continue;
            if ("V1_2_29__chat_target_refs.sql".equals(script.getFilename())) {
                // Only this nullable historical snapshot column is reviewed; no backfill or other DDL.
                assertThat(stripComments(readScript(script)).replaceAll("\\s+", " ").trim())
                        .isEqualTo("ALTER TABLE ai_chat_message ADD COLUMN server_target_refs_json MEDIUMTEXT NULL;");
                continue;
            }
            if ("V1_2_96__chat_continuation_successor.sql".equals(script.getFilename())) {
                assertThat(stripComments(readScript(script)).replaceAll("\\s+", " ").trim())
                        .isEqualTo("ALTER TABLE ai_chat_continuation ADD COLUMN successor_run_id VARCHAR(64) NULL; "
                                + "CREATE UNIQUE INDEX uk_chat_continuation_successor ON ai_chat_continuation (successor_run_id);");
                continue;
            }
            if ("V1_2_26__chat_session_workspace.sql".equals(script.getFilename())) {
                assertThat(stripComments(readScript(script)).replaceAll("\\s+", " ").trim())
                        .isEqualTo("ALTER TABLE ai_chat_session ADD COLUMN workspace_cluster_id BIGINT NULL; CREATE INDEX idx_chat_session_workspace ON ai_chat_session (workspace_cluster_id, updated_at);");
                continue;
            }
            if ("V1_2_54__host_security_schedule.sql".equals(script.getFilename())) {
                String reviewed = stripComments(readScript(script));
                assertThat(java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                        .digest(reviewed.getBytes(StandardCharsets.UTF_8))))
                        .as("V1_2_54 exact approved H-3 schedule columns, occurrence states and active-scan reservation")
                        .isEqualTo("26f00d7dd1d9b7514016e821b5fba894a54330166800bca7ddf0ac6c00013fa0");
                continue;
            }
            if ("V1_2_55__host_security_notification.sql".equals(script.getFilename())) {
                String reviewed = stripComments(readScript(script));
                assertThat(java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                        .digest(reviewed.getBytes(StandardCharsets.UTF_8))))
                        .as("V1_2_55 exact approved H-3B notification outbox and waiting-expiry states")
                        .isEqualTo("f5e1b2e6b69c94e671477ac00fbd24ea7cfa0fafaddbbcc2c4cccc55b47be4ce");
                continue;
            }
            if ("V1_2_56__host_security_report.sql".equals(script.getFilename())) {
                String reviewed = stripComments(readScript(script));
                assertThat(java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                        .digest(reviewed.getBytes(StandardCharsets.UTF_8))))
                        .as("V1_2_56 exact approved H-4 report snapshot/PDF metadata")
                        .isEqualTo("bddcce69c71b9873d757ee050c215076a28a3bfb9f70a6cd3c62c1d1dcb7cf75");
                continue;
            }
            Map<String, String> reviewedAdditions = Map.ofEntries(
                    Map.entry("V1_2_9__cluster_membership_revision.sql", "c102b051b2f4e203ce5cc95b95b550b752ba6f900f218a2e815b87244faf625e"),
                    Map.entry("V1_2_10__server_tool_results.sql", "142688e242a8b784afb2c08b4702953b9009377c1cf6843b7f61731950b6e8e2"),
                    Map.entry("V1_2_11__agent_team_bound_facts.sql", "bf3e77dff84974e2afb3c2240fbe85287e0b136d88d326334ac0521fb5c28220"),
                    Map.entry("V1_2_44__session_summary_embedding_index.sql", "96f716c1091450af2efd699b3dddf9da4fe494279a17d3289a52bda22a67c0de"),
                    Map.entry("V1_2_45__job_task_query_indexes.sql", "f21e58c15ed0b57ed8d6ab0f2405d3812107724a6cb28b7aaadf4ba5ec3a6f4c"),
                    Map.entry("V1_2_46__pause_retired_session_goals.sql", "82de058558c5e10c511e27aa89c2cfe8244fc445c5cf378e29736c523c997914"),
                    Map.entry("V1_2_47__registration_detection_parsed_index.sql", "721c8e7deb5cf3ed4234264fece507bbbd28d4c1d91c6256cc667461f516cc4f"),
                    Map.entry("V1_2_48__agent_status_heartbeat_index.sql", "41ec7ab866cd741c66ebadd12a48300c5a2e6140b138bea943517e20cb965747"),
                    Map.entry("V1_2_50__chat_queue_delivery.sql", "da4bd636e11588540c06a413a6996793ef61e782a56f5f0ff8fe0c8909bec43e"),
                    Map.entry("V1_2_52__job_result_payload.sql", "936b9f256568913084dcae927a09b9264313728c405c63152122544baeb8cdc9"),
                    Map.entry("V1_2_70__host_ssh_key.sql", "1ad1f7e0ac43b16798c5b749013d895fec89ad0ba20f6ba5e5d8e0c3b3c7654a"));
            if (reviewedAdditions.containsKey(script.getFilename())) {
                String reviewed = stripComments(readScript(script));
                assertThat(java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                        .digest(reviewed.getBytes(StandardCharsets.UTF_8))))
                        .as("Exact reviewed additive membership, trusted result or bound scope migration: %s", script.getFilename())
                        .isEqualTo(reviewedAdditions.get(script.getFilename()));
                continue;
            }
            if ("V1_2_8__agent_team_one_round_consultation.sql".equals(script.getFilename())) {
                String reviewed = stripComments(readScript(script));
                assertThat(java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                        .digest(reviewed.getBytes(StandardCharsets.UTF_8))))
                        .as("V1_2_8 exact approved one-round columns, generated keys and relations")
                        .isEqualTo("e237db5a96111d77f32c2b171c5ffeb8acee277e01e74d8eb61219eef295867b");
                continue;
            }
            if ("V1_2_7__agent_team_credential_metadata.sql".equals(script.getFilename())) {
                String reviewed = stripComments(readScript(script));
                assertThat(java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                        .digest(reviewed.getBytes(StandardCharsets.UTF_8))))
                        .as("V1_2_7 exact approved non-secret three-column credential metadata")
                        .isEqualTo("c5ca6a6d1d36f97ebe8da758722f21a1885c6b97c46c6ef1fc4b9ca61d97094f");
                continue;
            }
            if ("V1_2_6__agent_team_model_input.sql".equals(script.getFilename())) {
                String reviewed = stripComments(readScript(script));
                assertThat(java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                        .digest(reviewed.getBytes(StandardCharsets.UTF_8))))
                        .as("V1_2_6 exact approved model input snapshot and call binding")
                        .isEqualTo("626d82c92df64eb2ece3e2da89dd834f29401147380b946e99f94e681b570faf");
                continue;
            }
            if ("V1_2_5__agent_team_execution_ledger.sql".equals(script.getFilename())) {
                String reviewed = stripComments(readScript(script));
                assertThat(java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                        .digest(reviewed.getBytes(StandardCharsets.UTF_8))))
                        .as("V1_2_5 exact approved root MODEL ledger and message relations")
                        .isEqualTo("07614d4fe33a30b907c4124264893cc79e919452c3460cc2fe5dfa6ed7551957");
                continue;
            }
            if ("V1_2_4__agent_team_foundation.sql".equals(script.getFilename())) {
                // Exact reviewed DDL, including CHECK literals and nullable composite FKs.
                // Any extra legacy write/ALTER/index (or author backfill) changes this digest.
                // Hash stripComments output: Java split discards trailing empty lines.
                String reviewed = stripComments(readScript(script));
                assertThat(java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                        .digest(reviewed.getBytes(StandardCharsets.UTF_8))))
                        .as("V1_2_4 exact approved additive schema; re-review any SQL change")
                        .isEqualTo("e6c09d46f67698441614864139e64fb6f2d4e19ae8ad2fe42eed703ee7123b33");
                continue;
            }
            // String literals may name legacy tables in read-only metadata queries.
            String sql = stripComments(readScript(script)).replaceAll("'(?:''|[^'])*'", "''");
            String withoutApprovedAdditions = sql.replaceAll("(?i)alter\\s+table\\s+ai_scheduled_task\\s+add\\s+column\\s+execution_user_id\\s+bigint\\s+null\\s*;", "")
                    .replaceAll("(?i)alter\\s+table\\s+ai_inspect_report\\s+add\\s+column\\s+(?:pending_task_id|execution_task_id|postprocess_state|postprocess_config_json)\\s+(?:varchar\\((?:32|64)\\)|text)\\s+null\\s*;", "")
                    .replaceAll("(?i)update\\s+ai_scheduled_task\\s+set\\s+execution_user_id\\s*=\\s*created_by\\s*;", "");
            if("V1_2_1__host_provision_attempt.sql".equals(script.getFilename())){
                for(String approved:List.of(
                        "ALTER TABLE host_credential MODIFY COLUMN provision_status VARCHAR(40) NOT NULL;",
                        "ALTER TABLE host_credential ADD COLUMN archived_at TIMESTAMP(6) NULL;",
                        "ALTER TABLE host_credential ADD COLUMN active_attempt_id VARCHAR(36) NULL;",
                        "ALTER TABLE host_credential ADD COLUMN latest_attempt_id VARCHAR(36) NULL;",
                        "ALTER TABLE host_credential ADD COLUMN target_revision BIGINT NOT NULL DEFAULT 1;",
                        "ALTER TABLE host_credential ADD COLUMN eligible_revision BIGINT NULL;",
                        "ALTER TABLE host_credential ADD COLUMN inspected_at TIMESTAMP(6) NULL;")){
                    assertThat(withoutApprovedAdditions).contains(approved);
                    withoutApprovedAdditions=withoutApprovedAdditions.replace(approved,"");
                }
            }
            if("V1_2_2__agent_address_provenance.sql".equals(script.getFilename())){
                for(String approved:List.of(
                        "ALTER TABLE agent ADD COLUMN reported_ip VARCHAR(64);",
                        "ALTER TABLE agent ADD COLUMN connection_ip VARCHAR(64);",
                        "ALTER TABLE agent ADD COLUMN ip_source VARCHAR(32);")){
                    assertThat(withoutApprovedAdditions).contains(approved);
                    withoutApprovedAdditions=withoutApprovedAdditions.replace(approved,"");
                }
                String approvedBackfill = "UPDATE agent SET reported_ip=ip, ip_source='' WHERE reported_ip IS NULL;";
                assertThat(withoutApprovedAdditions).contains(approvedBackfill);
                withoutApprovedAdditions = withoutApprovedAdditions.replace(approvedBackfill, "");
            }
            if ("V1_2_3__resource_ai_agent.sql".equals(script.getFilename())) {
                for (String approved : List.of(
                        "ALTER TABLE ai_chat_session ADD COLUMN resource_agent_id varchar(64) NULL;",
                        "CREATE INDEX idx_ai_chat_session_resource ON ai_chat_session (resource_agent_id);",
                        "ALTER TABLE ai_chat_session ADD CONSTRAINT fk_ai_chat_session_resource\n"
                                + "    FOREIGN KEY (resource_agent_id) REFERENCES resource_ai_agent(id) ON DELETE RESTRICT ON UPDATE RESTRICT;")) {
                    assertThat(withoutApprovedAdditions).contains(approved);
                    withoutApprovedAdditions = withoutApprovedAdditions.replace(approved, "");
                }
            }
            if ("V1_2_15__dispatch_resource_provenance.sql".equals(script.getFilename())) {
                for (String approved : List.of(
                        "ALTER TABLE dispatch_confirmation ADD COLUMN signature_version integer NOT NULL DEFAULT 1;",
                        "ALTER TABLE dispatch_confirmation ADD COLUMN provenance_json MEDIUMTEXT NULL;",
                        "ALTER TABLE task ADD COLUMN provenance_json MEDIUMTEXT NULL;",
                        "ALTER TABLE dispatch_confirmation ADD CONSTRAINT ck_dispatch_confirmation_provenance\n"
                                + "    CHECK ((signature_version = 1 AND provenance_json IS NULL)\n"
                                + "        OR (signature_version = 2 AND provenance_json IS NOT NULL));")) {
                    assertThat(withoutApprovedAdditions).contains(approved);
                    withoutApprovedAdditions = withoutApprovedAdditions.replace(approved, "");
                }
            }
            if ("V1_2_16__job_send_ledger.sql".equals(script.getFilename())) {
                for (String approved : List.of(
                        "ALTER TABLE job ADD COLUMN target_generation BIGINT NULL;",
                        "ALTER TABLE job ADD COLUMN bound_required BOOLEAN NOT NULL DEFAULT FALSE;",
                        "ALTER TABLE job ADD CONSTRAINT ck_job_target_generation CHECK (target_generation IS NULL OR target_generation > 0);",
                        "ALTER TABLE job ADD CONSTRAINT ck_job_bound_generation CHECK (bound_required = FALSE OR target_generation IS NOT NULL);",
                        "ALTER TABLE task_target_snapshot_item ADD CONSTRAINT uq_send_snapshot_identity UNIQUE (task_id, agent_id, generation);",
                        "ALTER TABLE job ADD CONSTRAINT fk_job_send_snapshot FOREIGN KEY (task_id, agent_id, target_generation)\n"
                                + "    REFERENCES task_target_snapshot_item (task_id, agent_id, generation);",
                        "ALTER TABLE job ADD CONSTRAINT uq_send_job_identity UNIQUE (id, task_id, agent_id, target_generation);")) {
                    assertThat(withoutApprovedAdditions).contains(approved);
                    withoutApprovedAdditions = withoutApprovedAdditions.replace(approved, "");
                }
            }
            if ("V1_2_18__team_tool_provision_references.sql".equals(script.getFilename())) {
                String approved = "ALTER TABLE ai_team_tool_call ADD CONSTRAINT uk_tool_internal_parent UNIQUE (parent_call_id,id);";
                assertThat(withoutApprovedAdditions).contains(approved);
                withoutApprovedAdditions = withoutApprovedAdditions.replace(approved, "");
            }
            if ("V1_2_58__host_security_usability.sql".equals(script.getFilename())) {
                for (String approved : List.of(
                        "ALTER TABLE host_security_scan ADD COLUMN ai_run_id VARCHAR(64) NULL;",
                        "ALTER TABLE host_security_finding ADD COLUMN severity_rationale MEDIUMTEXT NULL;")) {
                    assertThat(withoutApprovedAdditions).contains(approved);
                    withoutApprovedAdditions = withoutApprovedAdditions.replace(approved, "");
                }
            }
            if ("V1_2_59__chat_continuation_fingerprint_split.sql".equals(script.getFilename())) {
                for (String approved : List.of(
                        "ALTER TABLE ai_chat_continuation ADD COLUMN authorization_digest CHAR(64) NULL;",
                        "ALTER TABLE ai_chat_continuation ADD COLUMN runtime_digest CHAR(64) NULL;")) {
                    assertThat(withoutApprovedAdditions).contains(approved);
                    withoutApprovedAdditions = withoutApprovedAdditions.replace(approved, "");
                }
            }
            if ("V1_2_61__host_security_turn_binding.sql".equals(script.getFilename())) {
                String approved = "ALTER TABLE host_security_scan ADD COLUMN ai_turn_id VARCHAR(64) NULL;";
                assertThat(withoutApprovedAdditions).contains(approved);
                withoutApprovedAdditions = withoutApprovedAdditions.replace(approved, "");
            }
            if ("V1_2_66__agent_runtime.sql".equals(script.getFilename())) {
                for (String approved : List.of(
                        "ALTER TABLE agent ADD COLUMN runtime_json MEDIUMTEXT NULL;",
                        "ALTER TABLE agent ADD COLUMN runtime_updated_at TIMESTAMP(6) NULL;")) {
                    assertThat(withoutApprovedAdditions).contains(approved);
                    withoutApprovedAdditions = withoutApprovedAdditions.replace(approved, "");
                }
            }
            if ("V1_2_67__agent_lifecycle.sql".equals(script.getFilename())) {
                String approved = "ALTER TABLE host_credential ADD COLUMN bootstrap_session_id VARCHAR(36) NULL;";
                assertThat(withoutApprovedAdditions).contains(approved);
                withoutApprovedAdditions = withoutApprovedAdditions.replace(approved, "");
            }
            if ("V1_2_63__monitor_shell_probe.sql".equals(script.getFilename())) {
                for (String approved : List.of(
                        "ALTER TABLE monitor_probe ADD COLUMN target_agent_id VARCHAR(64) NULL;",
                        "ALTER TABLE monitor_probe ADD COLUMN target_generation BIGINT NULL;",
                        "ALTER TABLE monitor_probe ADD COLUMN script_content MEDIUMTEXT NULL;",
                        "ALTER TABLE monitor_probe ADD COLUMN result_contract_json MEDIUMTEXT NULL;",
                        "ALTER TABLE monitor_probe ADD COLUMN alert_json MEDIUMTEXT NULL;",
                        "ALTER TABLE monitor_probe ADD COLUMN alert_state VARCHAR(16) NULL;")) {
                    assertThat(withoutApprovedAdditions).contains(approved);
                    withoutApprovedAdditions = withoutApprovedAdditions.replace(approved, "");
                }
            }
            assertThat(withoutApprovedAdditions).as("%s 除明确的lite新增字段外不得ALTER", script.getFilename()).doesNotContainPattern("(?i)\\balter\\b");
            assertThat(sql).as("%s 不得包含 DROP", script.getFilename()).doesNotContainPattern("(?i)\\bdrop\\b");
            for (String legacy : LEGACY_TABLES) {
                assertThat(withoutApprovedAdditions).as("%s 不得碰存量表 %s", script.getFilename(), legacy)
                        .doesNotContainPattern("(?i)\\b(?:create|alter|drop|truncate)\\s+table\\s+"
                                + "(?:if\\s+(?:not\\s+)?exists\\s+)?(?:`?\\w+`?\\.)?`?" + legacy + "`?\\b")
                        .doesNotContainPattern("(?i)\\b(?:insert\\s+into|update|delete\\s+from)\\s+"
                                + "(?:`?\\w+`?\\.)?`?" + legacy + "`?\\b")
                        .doesNotContainPattern("(?i)\\bcreate\\s+(?:unique\\s+)?index\\s+`?\\w+`?\\s+on\\s+"
                                + "(?:`?\\w+`?\\.)?`?" + legacy + "`?\\b");
            }
        }
    }

    @Test
    @DisplayName("Flyway validate 通过（validate-on-migrate 的启动即 fail-fast 语义）")
    void flywayValidate_passes() {
        assertThatNoException().isThrownBy(() -> flyway.validate());
    }

    @Test
    @DisplayName("启动一致性校验器在迁移后的库上报告零违规（实体 ↔ DDL 逐字段对齐）")
    void schemaConsistencyChecker_reportsNoViolation() {
        WorkflowSchemaConsistencyChecker checker = new WorkflowSchemaConsistencyChecker(dataSource, true);
        assertThat(checker.verify()).isEmpty();
    }

    // ---------- Script parsing helpers ----------

    private static Resource[] migrationScripts() throws IOException {
        // Java migrations also create db/migration under classes/. Search every root,
        // otherwise classpath: stops there and silently misses resources/ SQL scripts.
        return resolver().getResources("classpath*:db/migration/*.sql");
    }

    private static List<String> scriptFileNames() throws IOException {
        List<String> names = new ArrayList<>();
        for (Resource script : migrationScripts()) {
            names.add(script.getFilename());
        }
        return names;
    }

    private static ResourcePatternResolver resolver() {
        return new PathMatchingResourcePatternResolver();
    }

    private static String readScript(Resource script) {
        try {
            return new String(script.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Strip SQL line comments and flatten to one line for regex matching. */
    private static String stripComments(String sql) {
        StringBuilder result = new StringBuilder();
        for (String line : sql.split("\n")) {
            int comment = line.indexOf("--");
            result.append(comment >= 0 ? line.substring(0, comment) : line).append('\n');
        }
        return result.toString();
    }

    // ---------- JDBC metadata helpers ----------

    private Map<String, Map<String, Boolean>> readColumns() throws SQLException {
        Map<String, Map<String, Boolean>> result = new LinkedHashMap<>();
        try (Connection connection = dataSource.getConnection()) {
            DatabaseMetaData meta = connection.getMetaData();
            for (String table : WORKFLOW_TABLES) {
                Map<String, Boolean> columns = new LinkedHashMap<>();
                // H2 matches metadata case-sensitively and stores unquoted identifiers in uppercase. Try both cases.
                for (String pattern : List.of(table, table.toUpperCase(Locale.ROOT))) {
                    try (ResultSet rs = meta.getColumns(null, null, pattern, null)) {
                        while (rs.next()) {
                            String column = rs.getString("COLUMN_NAME").toLowerCase(Locale.ROOT);
                            boolean nullable = "YES".equalsIgnoreCase(rs.getString("IS_NULLABLE"));
                            columns.put(column, nullable);
                        }
                    }
                    if (!columns.isEmpty()) {
                        break;
                    }
                }
                result.put(table, columns);
            }
        }
        return result;
    }

    /** Uppercase index names mapped to columns ordered by ORDINAL_POSITION. */
    private static Map<String, List<String>> readIndexColumns(DatabaseMetaData meta, String table) throws SQLException {
        Map<String, List<String>> result = new LinkedHashMap<>();
        for (boolean unique : new boolean[]{true, false}) {
            for (String pattern : List.of(table, table.toUpperCase(Locale.ROOT))) {
                boolean found = false;
                try (ResultSet rs = meta.getIndexInfo(null, null, pattern, unique, false)) {
                    while (rs.next()) {
                        String indexName = rs.getString("INDEX_NAME");
                        if (indexName == null) {
                            continue;
                        }
                        List<String> columns = result.computeIfAbsent(
                                indexName.toUpperCase(Locale.ROOT), key -> new ArrayList<>());
                        short ordinal = rs.getShort("ORDINAL_POSITION");
                        while (columns.size() < ordinal) {
                            columns.add(null);
                        }
                        columns.set(ordinal - 1, rs.getString("COLUMN_NAME").toUpperCase(Locale.ROOT));
                        found = true;
                    }
                }
                if (found) {
                    break;
                }
            }
        }
        return result;
    }

    // ---------- Expected column definitions ----------

    private static Map<String, Boolean> cols(Map.Entry<String, Boolean>... entries) {
        Map<String, Boolean> result = new LinkedHashMap<>();
        for (Map.Entry<String, Boolean> entry : entries) {
            result.put(entry.getKey(), entry.getValue());
        }
        return result;
    }

    private static Map.Entry<String, Boolean> entry(String name, boolean nullable) {
        return Map.entry(name, nullable);
    }
}
