package com.easyshell.server.workflow;

import com.easyshell.server.config.WorkflowSchemaConsistencyChecker;
import com.easyshell.server.model.entity.Workflow;
import com.easyshell.server.model.entity.WorkflowApproval;
import com.easyshell.server.model.entity.WorkflowNodeRun;
import com.easyshell.server.model.entity.WorkflowRun;
import com.easyshell.server.model.entity.WorkflowVersion;
import com.easyshell.server.repository.WorkflowApprovalRepository;
import com.easyshell.server.repository.WorkflowNodeRunRepository;
import com.easyshell.server.repository.WorkflowRepository;
import com.easyshell.server.repository.WorkflowRunRepository;
import com.easyshell.server.repository.WorkflowVersionRepository;
import jakarta.persistence.EntityManagerFactory;
import jakarta.persistence.Table;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.test.context.ActiveProfiles;

import javax.sql.DataSource;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Compare mapped entities to Flyway DDL field by field (design §5.4, C-16 startup validation).
 *
 * <p>After real H2 migrations, the workflow entities match the DDL, the
 * context starts, and the five repositories can read and write the resulting
 * tables. Negative cases introduce missing columns, missing unique keys,
 * changed nullability, or a missing table; each must be reported at startup.</p>
 *
 * <p>Hibernate {@code ddl-auto=validate} would report dialect noise: H2 reports
 * MEDIUMTEXT as VARCHAR, while MySQLDialect expects CLOB for an @Lob String.
 * Compare column names, nullability, lengths, primary keys, unique keys, and
 * indexes for stable and broader coverage across dialects.</p>
 */
@DataJpaTest(showSql = false)
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ActiveProfiles("test")
@DisplayName("工作流 schema 一致性 — 实体与 Flyway DDL 逐字段对齐（fail-fast）")
class WorkflowSchemaConsistencyTest {

    @Autowired
    private DataSource dataSource;

    @Autowired
    private Flyway flyway;

    @Autowired
    private EntityManagerFactory entityManagerFactory;

    @Autowired
    private WorkflowRepository workflowRepository;

    @Autowired
    private WorkflowVersionRepository workflowVersionRepository;

    @Autowired
    private WorkflowRunRepository workflowRunRepository;

    @Autowired
    private WorkflowNodeRunRepository workflowNodeRunRepository;

    @Autowired
    private WorkflowApprovalRepository workflowApprovalRepository;

    @Test
    @DisplayName("校验器清单覆盖全部工作流 JPA 实体")
    void checkerEntityListMatchesWorkflowJpaEntities() throws Exception {
        var field = WorkflowSchemaConsistencyChecker.class.getDeclaredField("WORKFLOW_ENTITIES");
        field.setAccessible(true);
        Set<?> checked = Set.copyOf((List<?>) field.get(null));
        Set<Class<?>> mapped = entityManagerFactory.getMetamodel().getEntities().stream()
                .map(entity -> entity.getJavaType())
                .filter(type -> type.isAnnotationPresent(Table.class)
                        && (type.getAnnotation(Table.class).name().startsWith("workflow")
                          || Set.of("dispatch_confirmation", "resource_ai_agent", "ai_chat_session", "ai_chat_message")
                                 .contains(type.getAnnotation(Table.class).name())))
                .collect(Collectors.toSet());
        assertThat(checked).isEqualTo(mapped);
        assertThat(mapped).hasSize(10);
    }

    @Test
    void migratedSchema_matchesEntitiesAndRepositoriesWork() {
        assertThat(flyway.info().applied()).isNotEmpty();

        WorkflowSchemaConsistencyChecker checker =
                new WorkflowSchemaConsistencyChecker(dataSource, true);
        assertThat(checker.verify()).isEmpty();

        Workflow workflow = new Workflow();
        workflow.setName("consistency-gate");
        workflow.setCreatedBy(1L);
        Workflow saved = workflowRepository.saveAndFlush(workflow);
        assertThat(workflowRepository.findById(saved.getId())).isPresent();

        WorkflowVersion version = new WorkflowVersion();
        version.setWorkflowId(saved.getId());
        version.setVersion(1);
        version.setDefinitionJson("{\"nodes\":[]}");
        version.setDefinitionSha256("a".repeat(64));
        WorkflowVersion savedVersion = workflowVersionRepository.saveAndFlush(version);
        assertThat(workflowVersionRepository.findDefinition(savedVersion.getId()))
                .contains("{\"nodes\":[]}");
        assertThat(workflowVersionRepository.findMaxVersion(saved.getId())).isEqualTo(1);

        WorkflowRun run = new WorkflowRun();
        run.setId("wfr-consistency-1");
        run.setWorkflowId(saved.getId());
        run.setVersionId(savedVersion.getId());
        run.setVersionNo(1);
        run.setStartedBy(1L);
        WorkflowRun savedRun = workflowRunRepository.saveAndFlush(run);
        assertThat(workflowRunRepository.findById(savedRun.getId())).isPresent();

        WorkflowNodeRun nodeRun = new WorkflowNodeRun();
        nodeRun.setId("wnr-consistency-1");
        nodeRun.setRunId(savedRun.getId());
        nodeRun.setNodeKey("step");
        nodeRun.setNodeType("script-exec");
        WorkflowNodeRun savedNodeRun = workflowNodeRunRepository.saveAndFlush(nodeRun);
        assertThat(workflowNodeRunRepository.findByRunId(savedRun.getId())).hasSize(1);

        WorkflowApproval approval = new WorkflowApproval();
        approval.setRunId(savedRun.getId());
        approval.setNodeKey("gate");
        approval.setNodeType("approval");
        approval.setTitle("consistency gate");
        approval.setExpiresAt(LocalDateTime.now().plusHours(1));
        WorkflowApproval savedApproval = workflowApprovalRepository.saveAndFlush(approval);
        assertThat(workflowApprovalRepository.findById(savedApproval.getId())).isPresent();
    }

    @Test
    void startupRejectsSchemaDriftAndReportsEachAffectedObject() throws Exception {
        String url = "jdbc:h2:mem:drift_" + UUID.randomUUID() + ";MODE=MySQL";
        try (var db = new SingleConnectionDataSource(url, "sa", "", true);
             var sql = db.getConnection().createStatement()) {
            Flyway.configure().dataSource(db).load().migrate();
            var checker = new WorkflowSchemaConsistencyChecker(db, true);
            assertThat(checker.verify()).isEmpty();
            try (var rows = sql.executeQuery(
                    "SELECT table_name FROM information_schema.tables WHERE LOWER(table_name) LIKE 'ai\\_team\\_%' ESCAPE '\\'")) {
                assertThat(rows.next()).isFalse();
            }

            sql.execute("alter table workflow drop column category");
            assertThat(checker.verify()).anyMatch(v -> v.contains("workflow.category"))
                    .allMatch(v -> v.contains("category"));
            assertThatThrownBy(() -> checker.run(null)).isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("workflow.category");

            sql.execute("alter table workflow_node_run drop constraint uk_node_run");
            sql.execute("alter table workflow alter column name set null");
            sql.execute("drop table workflow_approval");
            sql.execute("alter table workflow_dispatch_approval_binding drop column dispatch_task_id");
            sql.execute("alter table resource_ai_agent drop column display_name");
            sql.execute("alter table ai_chat_session alter column title varchar(64)");
            var beforeKeyRemoval = checker.verify();
            assertThat(beforeKeyRemoval)
                    .anyMatch(v -> v.contains("uk_node_run[RUN_ID, NODE_KEY, ATTEMPT]"))
                    .anyMatch(v -> v.startsWith("workflow.name"))
                    .anyMatch(v -> v.startsWith("workflow_approval"))
                    .anyMatch(v -> v.startsWith("workflow_dispatch_approval_binding.dispatch_task_id"))
                    .anyMatch(v -> v.startsWith("resource_ai_agent.display_name"))
                    .anyMatch(v -> v.startsWith("ai_chat_session.title"));

            String binding = "workflow_dispatch_approval_binding";
            var columnErrors = beforeKeyRemoval.stream().filter(v -> v.startsWith(binding)).toList();
            assertThat(columnErrors).hasSize(1);
            sql.execute("alter table workflow_dispatch_approval_binding drop primary key");
            var afterKeyRemoval = checker.verify().stream().filter(v -> v.startsWith(binding)).toList();
            assertThat(afterKeyRemoval).hasSize(2).containsAll(columnErrors);

            sql.execute("drop table workflow_dispatch_approval_binding");
            assertThat(checker.verify()).filteredOn(v -> v.startsWith(binding))
                    .singleElement().isNotIn(afterKeyRemoval);
        }
    }
}
