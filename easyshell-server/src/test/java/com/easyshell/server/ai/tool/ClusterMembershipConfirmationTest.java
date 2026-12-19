package com.easyshell.server.ai.tool;

import com.easyshell.server.ai.context.ChatExecutionMode;
import com.easyshell.server.ai.orchestrator.AgentEvent;
import com.easyshell.server.ai.orchestrator.OrchestrationRun;
import com.easyshell.server.ai.orchestrator.PlatformOperationConfirmationManager;
import com.easyshell.server.ai.orchestrator.PlatformOperationGate;
import com.easyshell.server.ai.orchestrator.ToolOutcome;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.easyshell.server.ai.tool.scope.ServerToolInvocation;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.model.entity.Cluster;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.repository.AgentRepository;
import com.easyshell.server.repository.ClusterAgentRepository;
import com.easyshell.server.repository.ClusterRepository;
import com.easyshell.server.repository.UserRepository;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.service.AuditLogService;
import com.easyshell.server.service.ClusterCatalog;
import com.easyshell.server.service.ClusterCustomFieldService;
import com.easyshell.server.service.ClusterMembershipService;
import com.easyshell.server.service.HostAclService;
import com.easyshell.server.service.HostIdentityService;
import com.easyshell.server.service.classification.RuleRepository;
import com.easyshell.server.service.impl.ClusterServiceImpl;
import com.easyshell.server.support.TemplateH2Database;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class ClusterMembershipConfirmationTest {
    @EnableTransactionManagement
    static class Transactions {}

    private final AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
    private final ClusterRepository clusters = mock(ClusterRepository.class);
    private ClusterCustomFieldService fields;
    private final UserRepository users = mock(UserRepository.class);
    private final AuditLogService audit = mock(AuditLogService.class);
    private final OrchestrationRun run = new OrchestrationRun();
    private final Cluster cluster = new Cluster();
    private JdbcTemplate jdbc;
    private ClusterManageTool tool;
    private HostAclService acl;
    private PlatformOperationConfirmationManager confirmations;
    private Map<String, Object> card;

    @BeforeEach void setup() {
        var source = new DriverManagerDataSource(TemplateH2Database.newUrl(";MODE=MySQL;DATABASE_TO_LOWER=TRUE"), "sa", "");
        jdbc = spy(new JdbcTemplate(source));
        fields = spy(new ClusterCustomFieldService(jdbc, new ObjectMapper()));
        jdbc.update("INSERT INTO cluster(id,name) VALUES(3,'prod')");
        for (String id : List.of("a", "b")) {
            jdbc.update("INSERT INTO agent(id,hostname,ip,status) VALUES(?,?,?,1)", id, id, "192.0.2.10");
            jdbc.update("INSERT INTO host_identity(agent_id,generation,active) VALUES(?,1,true)", id);
        }
        jdbc.update("INSERT INTO cluster_agent(cluster_id,agent_id) VALUES(3,'a')");
        cluster.setId(3L);
        cluster.setName("prod");
        when(clusters.findById(3L)).thenReturn(Optional.of(cluster));
        var links = mock(ClusterAgentRepository.class);
        var agents = mock(AgentRepository.class);
        jdbc.update("UPDATE agent SET hostname='existing' WHERE id='a'");
        var actor = new User();
        actor.setId(1L);
        when(users.findById(1L)).thenReturn(Optional.of(actor));
        when(users.findByIdForUpdate(1L)).thenReturn(Optional.of(actor));
        acl = spy(new HostAclService(new HostIdentityService(jdbc, agents), users));
        context.registerBean(DataSourceTransactionManager.class, () -> new DataSourceTransactionManager(source));
        context.registerBean(JdbcTemplate.class, () -> jdbc);
        context.registerBean(ClusterRepository.class, () -> clusters);
        context.registerBean(ClusterAgentRepository.class, () -> links);
        context.registerBean(AgentRepository.class, () -> agents);
        context.registerBean(ClusterCustomFieldService.class, () -> fields);
        context.registerBean(ClusterCatalog.class, () -> mock(ClusterCatalog.class));
        context.registerBean(RuleRepository.class, () -> mock(RuleRepository.class));
        context.registerBean(UserRepository.class, () -> users);
        context.registerBean(HostAclService.class, () -> acl);
        context.registerBean(AuditLogService.class, () -> audit);
        context.register(Transactions.class, ClusterServiceImpl.class, ClusterMembershipService.class, LiteUserAccess.class, SensitiveDataFilter.class,
                PlatformOperationConfirmationManager.class, PlatformOperationGate.class, ClusterManageTool.class);
        context.refresh();
        confirmations = context.getBean(PlatformOperationConfirmationManager.class);
        tool = context.getBean(ClusterManageTool.class).forUser(1L, "");
        run.bindExecutionMode(ChatExecutionMode.BUILD);
        decide(true, event -> {});
    }

    @AfterEach void close() { context.close(); }

    private ServerToolInvocation.Captured<String> add(String host) {
        var actor = new AiToolContext(1L, "ip", "session-1", new AiToolContext.Global());
        return run.call(() -> ServerToolInvocation.capture(run.newToolInvocationId(), actor, "requestAddClusterMembers",
                () -> tool.requestAddClusterMembers(3L, List.of(host))));
    }

    @Test void onlyACommittedMembershipChangeIsReportedAsSuccess() {
        var unchanged = add("a");
        assertThat(unchanged.admitted()).isFalse();
        assertThat(unchanged.outcome().status()).isEqualTo(ToolOutcome.Status.REJECTED);
        var added = add("b");
        assertThat(added.admitted()).isTrue();
        assertThat(added.outcome().status()).isEqualTo(ToolOutcome.Status.SUCCEEDED);
        assertThat(added.outcome().code()).isEqualTo("CLUSTER_MEMBERS_ADDED");
        assertThat(members()).containsExactly("a", "b");
    }

    private void decide(boolean accept, Consumer<AgentEvent> beforeDecision) {
        run.bindSession("session-1", event -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            assertThat(event.getType()).isEqualTo(AgentEvent.Type.PLATFORM_OPERATION_CONFIRMATION);
            card = event.getPlatformOperationData();
            assertThat(card).doesNotContainKeys("title", "risk");
            String id = (String) card.get("operationId");
            assertThat(id).isNotBlank();
            assertThat(confirmations.decide(id, "session-1", 2L, true, "ip")).isFalse();
            assertThat(confirmations.decide(id, "other", 1L, true, "ip")).isFalse();
            beforeDecision.accept(event);
            assertThat(confirmations.decide(id, "session-1", 1L, accept, "ip")).isTrue();
            assertThat(confirmations.decide(id, "session-1", 1L, true, "ip")).isFalse();
        });
    }

    @Test void missingRunAndPlanCannotPrepareAnyMutation() {
        assertThat(tool.requestAddClusterMembers(3L, List.of("b"))).contains("只能在有效 AI 对话中发起");
        run.bindExecutionMode(ChatExecutionMode.PLAN);
        assertThat(run.call(() -> tool.requestAddClusterMembers(3L, List.of("b")))).contains("Plan 模式");
        run.call(() -> tool.requestRemoveClusterMember(3L, "a"));
        run.call(() -> tool.requestCreateCluster("new", null));
        run.call(() -> tool.requestUpdateCluster(3L, "new", null));
        run.call(() -> tool.requestDeleteCluster(3L));
        assertThat(card).isNull();
        verifyNoInteractions(clusters, acl, audit);
    }

    @Test void springBoundMixedAddIsConfirmedAndAuditedExactlyOnce() {
        decide(true, event -> assertThat(members()).containsExactly("a"));
        assertThat(run.call(() -> tool.requestAddClusterMembers(3L, List.of("b", "a", "b"))))
                .contains("已将 1 台主机加入集群");
        assertThat(card).containsEntry("action", "ADD_CLUSTER_MEMBERS").containsEntry("target", "prod")
                .containsEntry("agentIds", List.of("b")).containsEntry("existingAgentIds", List.of("a"))
                .containsEntry("generations", Map.of("a", 1L, "b", 1L));
        assertThat(members()).containsExactly("a", "b");
        verify(acl, times(2)).requireActiveGenerations(1L, List.of("a", "b"));
        verify(acl, never()).canAccess(anyLong(), anyString());
        verify(audit).logSync(1L, "USER", "AI_PLATFORM_OPERATION_CONFIRM", "ai_platform_operation",
                (String) card.get("operationId"), "ADD_CLUSTER_MEMBERS", "ip", "confirmed");
        verify(audit).logSync(1L, "AI", "AI_PLATFORM_ADD_CLUSTER_MEMBERS", "cluster", "3", "b", null, "success");
    }

    @Test void missingOrUnchangedSelectionNeverOffersPartialAdd() {
        run.call(() -> tool.requestAddClusterMembers(3L, List.of("missing", "b")));
        run.call(() -> tool.requestAddClusterMembers(3L, List.of("a")));
        assertThat(card).isNull();
        assertThat(members()).containsExactly("a");
        verifyNoInteractions(audit);
    }

    @Test void allLedgersPrecedeActorAndOneAgentBatchInAnApprovedMixedAdd() {
        clearInvocations(jdbc, users);
        run.call(() -> tool.requestAddClusterMembers(3L, List.of("b", "a")));
        assertThat(members()).containsExactly("a", "b");
        var order = inOrder(jdbc, users);
        order.verify(jdbc).query(argThat((String sql) -> sql.contains("FROM agent WHERE id IN") && !sql.endsWith("FOR UPDATE")),
                any(RowCallbackHandler.class), any(Object[].class));
        order.verify(jdbc).query(contains("FROM cluster WHERE id=? FOR UPDATE"), any(RowMapper.class), eq(3L));
        order.verify(jdbc).query(contains("FROM host_identity WHERE agent_id = ? FOR UPDATE"), any(RowMapper.class), eq("a"));
        order.verify(jdbc).query(contains("FROM host_identity WHERE agent_id = ? FOR UPDATE"), any(RowMapper.class), eq("b"));
        order.verify(users).findByIdForUpdate(1L);
        order.verify(jdbc).query(argThat((String sql) -> sql.contains("FROM agent WHERE id IN") && sql.endsWith("FOR UPDATE")),
                any(RowCallbackHandler.class), any(Object[].class));
        verify(jdbc, times(2)).query(contains("FROM agent WHERE id IN"), any(RowCallbackHandler.class), any(Object[].class));
        verify(jdbc, times(2)).query(contains("FROM host_identity WHERE agent_id = ? FOR UPDATE"), any(RowMapper.class), anyString());
    }

    @Test void unavailableOrAliasedAgentBlocksAllAffectedPreviews() {
        jdbc.update("UPDATE agent SET lifecycle_state='DELETING' WHERE id='a'");
        assertNoHostMutationCard();
        jdbc.update("UPDATE agent SET lifecycle_state=NULL WHERE id='a'");
        jdbc.execute("ALTER TABLE agent ALTER COLUMN id VARCHAR_IGNORECASE(64) NOT NULL");
        jdbc.update("UPDATE agent SET id='A' WHERE id='a'");
        assertNoHostMutationCard();
        jdbc.update("DELETE FROM agent WHERE id='A'");
        assertNoHostMutationCard();
        verifyNoInteractions(audit);
    }

    private void assertNoHostMutationCard() {
        run.call(() -> tool.requestAddClusterMembers(3L, List.of("a", "b")));
        run.call(() -> tool.requestRemoveClusterMember(3L, "a"));
        run.call(() -> tool.requestDeleteCluster(3L));
        assertThat(card).isNull();
        assertThat(members()).containsExactly("a");
    }

    @Test void hostnameOrLifecycleChangesAtApprovalInvalidateLockedTargets() {
        decide(true, event -> jdbc.update("UPDATE agent SET hostname='renamed' WHERE id='a'"));
        assertThat(run.call(() -> tool.requestRemoveClusterMember(3L, "a"))).isEqualTo("CLUSTER_CANDIDATE_CHANGED");
        decide(true, event -> jdbc.update("UPDATE agent SET lifecycle_state='DELETING'"));
        assertThat(run.call(() -> tool.requestAddClusterMembers(3L, List.of("b")))).isEqualTo("CLUSTER_CANDIDATE_CHANGED");
        jdbc.update("UPDATE agent SET lifecycle_state=NULL");
        assertThat(run.call(() -> tool.requestDeleteCluster(3L))).isEqualTo("CLUSTER_CANDIDATE_CHANGED");
        assertThat(members()).containsExactly("a");
        verify(clusters, never()).deleteById(anyLong());
    }

    @Test void multilineDescriptionStaysPrivateButItsOriginalValueStillFencesEveryApproval() {
        jdbc.update("UPDATE cluster SET description=? WHERE id=3", "line one\nline two");
        decide(true, event -> {
            assertThat(card).doesNotContainKeys("description", "currentDescription");
            assertThat(card.toString()).doesNotContain("line one");
            jdbc.update("UPDATE cluster SET description=CONCAT(description,'x') WHERE id=3");
        });
        assertThat(run.call(() -> tool.requestAddClusterMembers(3L, List.of("b")))).isEqualTo("CLUSTER_CANDIDATE_CHANGED");
        assertThat(run.call(() -> tool.requestRemoveClusterMember(3L, "a"))).isEqualTo("CLUSTER_CANDIDATE_CHANGED");
        assertThat(run.call(() -> tool.requestDeleteCluster(3L))).isEqualTo("CLUSTER_CANDIDATE_CHANGED");
        assertThat(members()).containsExactly("a");
        decide(true, event -> {});
        run.call(() -> tool.requestAddClusterMembers(3L, List.of("b")));
        assertThat(members()).containsExactly("a", "b");
        run.call(() -> tool.requestRemoveClusterMember(3L, "a"));
        assertThat(members()).containsExactly("b");
        run.call(() -> tool.requestDeleteCluster(3L));
        verify(clusters).deleteById(3L);
    }

    @Test void replacingEvenTheUnchangedPartOfAMixedSelectionRejectsTheWholeAdd() {
        decide(true, event -> jdbc.update("UPDATE host_identity SET generation=2 WHERE agent_id='a'"));
        assertThat(run.call(() -> tool.requestAddClusterMembers(3L, List.of("a", "b"))))
                .isEqualTo("CLUSTER_CANDIDATE_CHANGED");
        assertThat(members()).containsExactly("a");
        verify(fields, never()).saveValues(anyLong(), anyList(), anyMap());
    }

    @Test void replacementDuringRemovalCannotDeleteMembershipOrFields() {
        decide(true, event -> jdbc.update("UPDATE host_identity SET generation=2 WHERE agent_id='a'"));
        assertThat(run.call(() -> tool.requestRemoveClusterMember(3L, "a"))).isEqualTo("CLUSTER_CANDIDATE_CHANGED");
        assertThat(members()).containsExactly("a");
        verify(fields, never()).deleteMember(anyLong(), anyString());
    }

    @Test void confirmedRemovalRequiresCurrentActorAndAuditsTheExactHost() {
        addPrivateField();
        run.call(() -> tool.requestRemoveClusterMember(3L, "a"));
        assertThat(card).containsEntry("action", "REMOVE_CLUSTER_MEMBER").containsEntry("agentId", "a")
                .containsEntry("hostname", "existing").containsEntry("generation", 1L)
                .containsEntry("fieldCount", 0).containsEntry("valueCount", 1)
                .containsOnlyKeys("action", "operationId", "target", "clusterId", "clusterName", "membershipRevision",
                        "agentId", "hostname", "generation", "fieldCount", "valueCount");
        assertThat(card.toString()).doesNotContain("private-label", "private-value");
        assertThat(members()).isEmpty();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM cluster_agent_field WHERE cluster_id=3", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM cluster_custom_field WHERE cluster_id=3", Integer.class)).isOne();
        verify(users).findByIdForUpdate(1L);
        verify(fields).deleteMember(3L, "a");
        verify(audit).logSync(1L, "AI", "AI_PLATFORM_REMOVE_CLUSTER_MEMBER", "cluster", "3", "a", null, "success");
    }

    @Test void rejectedConfirmationNeverMutatesTheCluster() {
        decide(false, event -> {});
        assertThat(run.call(() -> tool.requestRemoveClusterMember(3L, "a"))).contains("不会执行");
        assertThat(members()).containsExactly("a");
        verify(users, never()).findByIdForUpdate(anyLong());
        verify(fields, never()).deleteMember(anyLong(), anyString());
    }

    @Test void actorRevocationOrModeChangeAtApprovalStopsExecution() {
        when(users.findByIdForUpdate(1L)).thenReturn(Optional.empty());
        assertThat(run.call(() -> tool.requestRemoveClusterMember(3L, "a"))).isEqualTo("CLUSTER_OPERATION_DENIED");
        when(users.findByIdForUpdate(1L)).thenReturn(Optional.of(new User()));
        decide(true, event -> run.bindExecutionMode(ChatExecutionMode.PLAN));
        assertThat(run.call(() -> tool.requestAddClusterMembers(3L, List.of("b")))).isEqualTo("PLATFORM_CONTEXT_CHANGED");
        verify(users, times(1)).findByIdForUpdate(1L);
        assertThat(members()).containsExactly("a");
    }

    @Test void failedSuccessAuditRollsBackMembershipAndRevision() {
        doThrow(new IllegalStateException("private detail")).when(audit).logSync(1L, "AI",
                "AI_PLATFORM_ADD_CLUSTER_MEMBERS", "cluster", "3", "b", null, "success");
        var result = add("b");
        assertThat(result.value()).isEqualTo("CLUSTER_OPERATION_FAILED");
        assertThat(result.outcome().status()).isEqualTo(ToolOutcome.Status.UNKNOWN);
        verify(audit).logSync(1L, "AI", "AI_PLATFORM_ADD_CLUSTER_MEMBERS", "cluster", "3", "b", null, "success");
        assertThat(members()).containsExactly("a");
        assertThat(jdbc.queryForObject("SELECT membership_revision FROM cluster WHERE id=3", Long.class)).isOne();
    }

    @Test void confirmedCreationUsesTheConfirmedNameAndActor() {
        when(clusters.save(any(Cluster.class))).thenAnswer(invocation -> {
            Cluster created = invocation.getArgument(0);
            created.setId(9L);
            return created;
        });
        assertThat(run.call(() -> tool.requestCreateCluster(" edge ", "desc"))).contains("已创建集群「edge」");
        assertThat(card).containsEntry("target", "edge").containsEntry("action", "CREATE_CLUSTER");
        verify(clusters).save(argThat(value -> value.getName().equals("edge") && value.getDescription().equals("desc")
                && value.getCreatedBy().equals(1L)));
        verify(audit).logSync(1L, "AI", "AI_PLATFORM_CREATE_CLUSTER", "cluster", "9", "edge", null, "success");
    }

    @Test void renameDuringReviewStopsMetadataOverwrite() {
        jdbc.update("UPDATE cluster SET description=? WHERE id=3", "line one\nline two");
        decide(true, event -> jdbc.update("UPDATE cluster SET name='renamed' WHERE id=3"));
        assertThat(run.call(() -> tool.requestUpdateCluster(3L, "new", "desc"))).isEqualTo("CLUSTER_CANDIDATE_CHANGED");
        assertThat(card).containsEntry("action", "UPDATE_CLUSTER").containsEntry("target", "prod → new")
                .containsEntry("description", "desc").doesNotContainKey("currentDescription");
        verify(clusters, never()).save(any(Cluster.class));
    }

    @Test void deletionStopsEvenIfMembershipReturnsToTheSameSet() {
        decide(true, event -> jdbc.update("UPDATE cluster SET membership_revision=3 WHERE id=3"));
        assertThat(run.call(() -> tool.requestDeleteCluster(3L))).isEqualTo("CLUSTER_CANDIDATE_CHANGED");
        assertThat(card).containsEntry("action", "DELETE_CLUSTER").containsEntry("memberIds", List.of("a"));
        verify(clusters, never()).deleteById(anyLong());
        assertThat(members()).containsExactly("a");
    }

    @Test void deletionReportsOnlyImpactCountsAndDeletesReviewedFields() {
        addPrivateField();
        run.call(() -> tool.requestDeleteCluster(3L));
        assertThat(card).containsEntry("fieldCount", 1).containsEntry("valueCount", 1)
                .containsOnlyKeys("action", "operationId", "target", "clusterId", "clusterName", "membershipRevision",
                        "memberIds", "generations", "fieldCount", "valueCount");
        assertThat(card.toString()).doesNotContain("private-label", "private-value");
        verify(clusters).deleteById(3L);
        assertThat(members()).isEmpty();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM cluster_agent_field WHERE cluster_id=3", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM cluster_custom_field WHERE cluster_id=3", Integer.class)).isZero();
    }

    @Test void unchangedCountsCannotAuthorizeDifferentValuesOrDefinitionsForEitherDeletion() {
        addPrivateField();
        for (boolean deleteCluster : List.of(true, false)) {
            for (String sql : List.of("UPDATE cluster_custom_field SET label=CONCAT(label,'x') WHERE id=11",
                    "UPDATE cluster_agent_field SET value_json=CONCAT(' ',value_json) WHERE field_id=11")) {
                decide(true, event -> assertThat(jdbc.update(sql)).isOne());
                assertThat(run.call(() -> deleteCluster ? tool.requestDeleteCluster(3L) : tool.requestRemoveClusterMember(3L, "a")))
                        .isEqualTo("CLUSTER_CANDIDATE_CHANGED");
                assertThat(card.toString()).doesNotContain("private-label", "private-value");
                assertThat(members()).containsExactly("a");
            }
        }
        verify(fields, never()).deleteMember(anyLong(), anyString());
        verify(fields, never()).deleteCluster(anyLong());
        verify(clusters, never()).deleteById(anyLong());
    }

    @Test void removalIgnoresOtherMembersValues() {
        addPrivateField();
        jdbc.update("INSERT INTO cluster_agent(cluster_id,agent_id) VALUES(3,'b')");
        jdbc.update("INSERT INTO cluster_agent_field VALUES(3,'b',11,'\"before\"',CURRENT_TIMESTAMP(6))");
        decide(true, event -> jdbc.update("UPDATE cluster_agent_field SET value_json='\"after\"' WHERE agent_id='b'"));
        run.call(() -> tool.requestRemoveClusterMember(3L, "a"));
        assertThat(members()).containsExactly("b");
        assertThat(card).containsEntry("valueCount", 1);
        assertThat(jdbc.queryForObject("SELECT value_json FROM cluster_agent_field WHERE cluster_id=3", String.class))
                .isEqualTo("\"after\"");
    }

    @Test void oversizedSelectionsAndRostersStopBeforeAclOrConfirmation() {
        assertThat(run.call(() -> tool.requestAddClusterMembers(3L, java.util.Collections.nCopies(501, "a"))))
                .isEqualTo("HOST_SELECTION_INVALID");
        jdbc.update("INSERT INTO cluster_agent(cluster_id,agent_id) SELECT 3,CONCAT('host-',n) FROM SYSTEM_RANGE(1,500) AS ids(n)");
        assertThat(run.call(() -> tool.requestDeleteCluster(3L))).isEqualTo("HOST_SELECTION_INVALID");
        assertThat(card).isNull();
        verifyNoInteractions(audit, acl);
    }

    @Test void ambiguousStoredRowsAndUnsafeNumericMetadataCannotProduceCards() {
        jdbc.update("UPDATE host_identity SET generation=? WHERE agent_id='a'", Long.MAX_VALUE);
        assertThat(run.call(() -> tool.requestRemoveClusterMember(3L, "a"))).isEqualTo("HOST_SELECTION_UNAVAILABLE");
        jdbc.update("UPDATE host_identity SET generation=1 WHERE agent_id='a'");
        jdbc.update("UPDATE cluster SET membership_revision=? WHERE id=3", Long.MAX_VALUE);
        assertThat(run.call(() -> tool.requestDeleteCluster(3L))).isEqualTo("CLUSTER_TARGET_INVALID");
        jdbc.update("UPDATE cluster SET membership_revision=1 WHERE id=3");
        addPrivateField();
        jdbc.execute("ALTER TABLE cluster_agent_field ALTER COLUMN agent_id VARCHAR_IGNORECASE(64) NOT NULL");
        jdbc.update("UPDATE cluster_agent_field SET agent_id='A' WHERE cluster_id=3");
        assertThat(run.call(() -> tool.requestRemoveClusterMember(3L, "a"))).isEqualTo("CLUSTER_CANDIDATE_CHANGED");
        assertThat(run.call(() -> tool.requestDeleteCluster(3L))).isEqualTo("CLUSTER_CANDIDATE_CHANGED");
        assertThat(card).isNull();
        verifyNoInteractions(audit);
    }

    @Test void incompleteMaskedOrUnrenderableTargetsNeverReachTheGate() {
        for (String name : List.of("***", "prod\nname", "name\u202E", "token=private", "[incomplete", "x".repeat(129))) {
            assertThat(run.call(() -> tool.requestCreateCluster(name, "desc"))).isEqualTo("CLUSTER_METADATA_INVALID");
        }
        assertThat(run.call(() -> tool.requestUpdateCluster(3L, "new", "x".repeat(513)))).isEqualTo("CLUSTER_METADATA_INVALID");
        assertThat(run.call(() -> tool.requestAddClusterMembers(3L, List.of("secret=private")))).isEqualTo("CLUSTER_METADATA_INVALID");
        assertThat(run.call(() -> tool.requestRemoveClusterMember(3L, "x".repeat(65)))).isEqualTo("CLUSTER_METADATA_INVALID");
        jdbc.update("UPDATE agent SET hostname='***' WHERE id='a'");
        assertThat(run.call(() -> tool.requestRemoveClusterMember(3L, "a"))).isEqualTo("CLUSTER_METADATA_INVALID");
        jdbc.update("UPDATE cluster SET name='password=private' WHERE id=3");
        assertThat(run.call(() -> tool.requestDeleteCluster(3L))).isEqualTo("CLUSTER_METADATA_INVALID");
        jdbc.update("UPDATE cluster SET name='prod' WHERE id=3");
        jdbc.update("UPDATE cluster_agent SET agent_id='***' WHERE cluster_id=3");
        jdbc.update("UPDATE agent SET id='***' WHERE id='a'");
        assertThat(run.call(() -> tool.requestDeleteCluster(3L))).isEqualTo("CLUSTER_METADATA_INVALID");
        assertThat(card).isNull();
        verifyNoInteractions(audit);
    }

    private void addPrivateField() {
        jdbc.update("INSERT INTO cluster_custom_field(id,cluster_id,label,field_type,created_at) "
                + "VALUES(11,3,'private-label','text',CURRENT_TIMESTAMP(6))");
        jdbc.update("INSERT INTO cluster_agent_field VALUES(3,'a',11,'\"private-value\"',CURRENT_TIMESTAMP(6))");
    }

    private List<String> members() {
        return jdbc.queryForList("SELECT agent_id FROM cluster_agent WHERE cluster_id=3 ORDER BY agent_id", String.class);
    }
}
