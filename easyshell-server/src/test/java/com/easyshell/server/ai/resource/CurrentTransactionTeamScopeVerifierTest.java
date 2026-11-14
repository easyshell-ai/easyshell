package com.easyshell.server.ai.resource;

import com.easyshell.server.ai.agent.AgentDefinitionRepository;
import com.easyshell.server.ai.team.execution.ResourceScopeVerifier;
import com.easyshell.server.ai.team.execution.TeamExecutionTypes.*;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.repository.*;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.service.ClusterMembershipService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.mock;

/** Actual current SQL qualifications and locks; repositories are unused by this boundary. */
class CurrentTransactionTeamScopeVerifierTest {
    private JdbcTemplate jdbc;
    private TransactionTemplate tx;
    private ResourceAgentService resources;
    private CurrentTransactionTeamScopeVerifier verifier;

    @BeforeEach void setup() {
        var source = new DriverManagerDataSource("jdbc:h2:mem:team_scope_" + UUID.randomUUID()
                + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        jdbc = new JdbcTemplate(source);
        jdbc.execute("CREATE TABLE sys_user(id bigint PRIMARY KEY,status int)");
        jdbc.execute("CREATE TABLE resource_ai_agent(id varchar(64) PRIMARY KEY,resource_type varchar(16),resource_id varchar(64),resource_generation bigint,display_name varchar(128),template_key varchar(50),archived boolean)");
        jdbc.execute("CREATE TABLE agent_definitions(id bigint PRIMARY KEY,name varchar(50),enabled boolean)");
        jdbc.execute("CREATE TABLE host_identity(agent_id varchar(64) PRIMARY KEY,generation bigint,active boolean)");
        jdbc.execute("CREATE TABLE agent(id varchar(64) PRIMARY KEY)");
        jdbc.execute("CREATE TABLE cluster(id bigint PRIMARY KEY,membership_revision bigint)");
        jdbc.execute("CREATE TABLE cluster_agent(cluster_id bigint,agent_id varchar(64),created_at timestamp,PRIMARY KEY(cluster_id,agent_id))");
        jdbc.update("INSERT INTO sys_user VALUES(1,1)");
        jdbc.update("INSERT INTO agent_definitions VALUES(1,'resource-cluster',true),(2,'resource-host',true)");
        jdbc.update("INSERT INTO host_identity VALUES('h',7,true)");
        jdbc.update("INSERT INTO agent VALUES('h')");
        jdbc.update("INSERT INTO cluster VALUES(9,3)");
        jdbc.update("INSERT INTO cluster_agent(cluster_id,agent_id) VALUES(9,'h')");
        jdbc.update("INSERT INTO resource_ai_agent VALUES('ra','CLUSTER','9',0,'cluster','resource-cluster',false)");
        var manager = new DataSourceTransactionManager(source);
        tx = new TransactionTemplate(manager);
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        resources = new ResourceAgentService(mock(ResourceAgentRepository.class), new LiteUserAccess(mock(UserRepository.class)),
                mock(AgentRepository.class), mock(ClusterRepository.class), mock(AgentDefinitionRepository.class),
                jdbc, manager, false, new ClusterMembershipService(jdbc));
        verifier = new CurrentTransactionTeamScopeVerifier(resources);
    }

    private BoundReadScope frozen() {
        return tx.execute(status -> bound(resources.resolveCurrentReadScopeInCurrentTransaction("ra", 1L, "test")));
    }

    private BoundReadScope bound(ResourceScope scope) {
        return new BoundReadScope("snapshot", 2, "capability-digest", Instant.parse("2026-11-14T00:00:00Z"),
                "session", new Initiator(scope.userId().toString(), scope.sourceIp()), scope.resourceAgentId(),
                scope.resourceType(), scope.resourceId(), scope.resourceGeneration(), scope.membershipRevision(), scope.hosts(),
                new BoundReadCaptureRef(1, "capture", "inventory-stats-cluster-v1", "capability-digest", "facts-digest"));
    }

    @Test void everyReadPurposeReturnsExactFrozenMetadataWithNoFactsContentClaim() {
        var frozen = frozen();
        for (var purpose : ResourceScopeVerifier.Purpose.values()) {
            tx.executeWithoutResult(status -> {
                var proof = verifier.lockAndVerify(frozen, purpose);
                assertThat(proof.verifiedScope()).isSameAs(frozen);
                assertThat(proof.verifiedScope().capture()).isEqualTo(frozen.capture());
            });
        }
        assertThat(jdbc.queryForObject("SELECT archived FROM resource_ai_agent WHERE id='ra'", Boolean.class)).isFalse();
    }

    @Test void wrongTypeIdentityGenerationAndRevisionCannotProduceProof() {
        var hosts = List.of(new ResourceScope.HostTarget("h", 7));
        var invalid = List.of(
                new ResourceScope("ra", ResourceType.HOST, "h", 7, 1L, "test", hosts),
                new ResourceScope("ra", ResourceType.CLUSTER, "10", 0, 1L, "test", hosts, 3),
                new ResourceScope("missing", ResourceType.CLUSTER, "9", 0, 1L, "test", hosts, 3),
                new ResourceScope("ra", ResourceType.CLUSTER, "9", 0, 1L, "test", List.of(new ResourceScope.HostTarget("h", 8)), 3),
                new ResourceScope("ra", ResourceType.CLUSTER, "9", 0, 1L, "test", hosts, 2));
        for (var scope : invalid) {
            assertThatThrownBy(() -> tx.execute(status -> verifier.lockAndVerify(bound(scope), ResourceScopeVerifier.Purpose.CLAIM)))
                    .isInstanceOf(BusinessException.class);
        }
    }

    @Test void currentDatabaseChangesRejectFrozenProofWithoutArchiving() {
        var frozen = frozen();
        jdbc.update("UPDATE host_identity SET generation=8 WHERE agent_id='h'");
        assertThatThrownBy(() -> tx.execute(status -> verifier.lockAndVerify(frozen, ResourceScopeVerifier.Purpose.RESULT_COMMIT)))
                .isInstanceOf(BusinessException.class);
        assertThat(jdbc.queryForObject("SELECT archived FROM resource_ai_agent WHERE id='ra'", Boolean.class)).isFalse();
    }

    @Test void hostResourceGenerationMustMatchCurrentPermanentIdentity() {
        jdbc.update("INSERT INTO resource_ai_agent VALUES('host-ra','HOST','h',7,'host','resource-host',false)");
        var scope = tx.execute(status -> resources.resolveCurrentReadScopeInCurrentTransaction("host-ra", 1L, "test"));
        var wrong = new ResourceScope("host-ra", ResourceType.HOST, "h", 8, 1L, "test",
                List.of(new ResourceScope.HostTarget("h", 8)));
        assertThatThrownBy(() -> tx.execute(status -> verifier.lockAndVerify(bound(wrong), ResourceScopeVerifier.Purpose.CLAIM)))
                .isInstanceOf(BusinessException.class);
        tx.executeWithoutResult(status -> assertThat(verifier.lockAndVerify(bound(scope), ResourceScopeVerifier.Purpose.CLAIM)
                .verifiedScope().resourceGeneration()).isEqualTo(7));
    }

    @Test void factsReferenceIsValueMetadataForRuntimeToValidateNotResourceContentEvidence() {
        var frozen = frozen();
        var metadata = new BoundReadCaptureRef(1, "different-capture", "inventory-stats-cluster-v1",
                frozen.digest(), "different-facts-digest");
        var other = new BoundReadScope(frozen.snapshotId(), frozen.schemaVersion(), frozen.digest(),
                frozen.capturedAt(), frozen.sessionId(), frozen.initiator(), frozen.bindingResourceAgentId(),
                frozen.resourceType(), frozen.resourceId(), frozen.resourceGeneration(), frozen.membershipRevision(), frozen.hosts(), metadata);
        tx.executeWithoutResult(status -> {
            var proof = verifier.lockAndVerify(other, ResourceScopeVerifier.Purpose.WORK_ADMISSION);
            assertThat(proof.verifiedScope()).isSameAs(other);
            assertThat(proof.verifiedScope().capture()).isEqualTo(metadata);
        });
    }

    @Test void noTransactionOrNullPurposeCannotProduceProof() {
        var frozen = frozen();
        assertThatThrownBy(() -> verifier.lockAndVerify(frozen, ResourceScopeVerifier.Purpose.MODEL_ADMISSION))
                .isInstanceOf(org.springframework.transaction.IllegalTransactionStateException.class);
        assertThatThrownBy(() -> tx.execute(status -> verifier.lockAndVerify(frozen, null))).isInstanceOf(NullPointerException.class);
    }
}
