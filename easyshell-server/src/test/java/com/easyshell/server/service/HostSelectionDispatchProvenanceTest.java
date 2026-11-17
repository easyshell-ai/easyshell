package com.easyshell.server.service;

import com.easyshell.server.ai.resource.*;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.dto.*;
import com.easyshell.server.repository.AgentRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.transaction.support.TransactionTemplate;
import java.util.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Real source/resource/identity rows exercise the same locking verifier used by confirmation recovery. */
class HostSelectionDispatchProvenanceTest {
    JdbcTemplate jdbc;
    TransactionTemplate tx;
    DispatchProvenanceService service;
    HostAclService hosts;
    final DispatchSource source = DispatchSource.chatSession("session", "192.0.2.1");

    @BeforeEach void setup() {
        var data = new DriverManagerDataSource("jdbc:h2:mem:selection_" + UUID.randomUUID()
                + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        jdbc = new JdbcTemplate(data);
        tx = new TransactionTemplate(new DataSourceTransactionManager(data));
        jdbc.execute("CREATE TABLE ai_chat_session(id varchar PRIMARY KEY,resource_agent_id varchar,archived_at timestamp)");
        jdbc.execute("CREATE TABLE host_identity(agent_id varchar PRIMARY KEY,generation bigint,active boolean)");
        jdbc.execute("CREATE TABLE agent(id varchar PRIMARY KEY)");
        jdbc.execute("CREATE TABLE resource_ai_agent(id varchar PRIMARY KEY,resource_type varchar,resource_id varchar,resource_generation bigint,archived boolean)");
        jdbc.update("INSERT INTO ai_chat_session VALUES('session',NULL,NULL)");
        for (String id : List.of("a", "z", "outside")) {
            jdbc.update("INSERT INTO agent VALUES(?)", id);
            jdbc.update("INSERT INTO host_identity VALUES(?,3,true)", id);
            jdbc.update("INSERT INTO resource_ai_agent VALUES(?,'HOST',?,3,false)", "binding-" + id, id);
        }
        hosts = mock(HostAclService.class);
        when(hosts.allowedForGeneration(eq(42L), anyString(), eq(3L), eq(HostAclService.Permission.EXECUTE))).thenReturn(true);
        service = new DispatchProvenanceService(jdbc, new ClusterMembershipService(jdbc),
                new HostIdentityService(jdbc, mock(AgentRepository.class)), new ObjectMapper());
    }

    ResourceScope proof(String id) {
        return new ResourceScope("binding-" + id, ResourceType.HOST, id, 3, 42L, source.sourceIp(),
                List.of(new ResourceScope.HostTarget(id, 3)));
    }

    DispatchProvenance capture() {
        return tx.execute(s -> service.captureSelected(source, 42L, List.of(proof("z"), proof("a"))));
    }

    List<TaskTargetSnapshot.Target> targets(DispatchProvenance frozen, String... ids) {
        return tx.execute(s -> {
            service.revalidateSource(frozen, 42L);
            var request = new TaskCreateRequest(); request.setAgentIds(List.of(ids));
            return service.lockTargets(request, 42L, frozen, mock(ClusterService.class), mock(TagService.class), hosts);
        });
    }

    @Test void unboundSessionRetainsBothHostProofsAndAllowsOnlyTheirTargets() {
        var frozen = capture();
        assertThat(frozen.mode()).isEqualTo(DispatchProvenance.Mode.HOST_SELECTION);
        assertThat(frozen.resourceProofs()).containsExactly(proof("a"), proof("z"));
        assertThat(targets(frozen, "z", "a")).containsExactly(
                new TaskTargetSnapshot.Target("a", 3), new TaskTargetSnapshot.Target("z", 3));
        assertThat(targets(frozen, "a")).containsExactly(new TaskTargetSnapshot.Target("a", 3));
        assertThatThrownBy(() -> targets(frozen, "outside")).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> targets(frozen)).isInstanceOf(BusinessException.class);
    }

    @Test void changedOrMissingUnexecutedProofStillRejectsRecovery() {
        var frozen = capture();
        jdbc.update("UPDATE host_identity SET generation=4 WHERE agent_id='z'");
        assertThatThrownBy(() -> targets(frozen, "a")).isInstanceOf(BusinessException.class);
        jdbc.update("UPDATE host_identity SET generation=3 WHERE agent_id='z'");
        jdbc.update("DELETE FROM resource_ai_agent WHERE resource_id='z'");
        assertThatThrownBy(() -> targets(frozen, "a")).isInstanceOf(BusinessException.class);
    }

    @Test void missingHostArchivedResourceAndChangedSessionFailClosed() {
        var frozen = capture();
        jdbc.update("DELETE FROM agent WHERE id='z'");
        assertThatThrownBy(() -> targets(frozen, "a")).isInstanceOf(BusinessException.class);
        jdbc.update("INSERT INTO agent VALUES('z')");
        jdbc.update("UPDATE resource_ai_agent SET archived=true WHERE resource_id='z'");
        assertThatThrownBy(() -> targets(frozen, "a")).isInstanceOf(BusinessException.class);
        jdbc.update("UPDATE ai_chat_session SET resource_agent_id='binding-a'");
        assertThatThrownBy(() -> targets(frozen, "a")).isInstanceOf(BusinessException.class);
        assertThatThrownBy(this::capture).isInstanceOf(BusinessException.class);
    }

    @Test void emptyProofsWrongActorIpAndSelectorsAreRejected() {
        assertThatThrownBy(() -> tx.execute(s -> service.captureSelected(source, 42L, List.of())))
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> tx.execute(s -> service.captureSelected(source, 43L, List.of(proof("a")))))
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> tx.execute(s -> service.captureSelected(
                DispatchSource.chatSession("session", "192.0.2.2"), 42L, List.of(proof("a")))))
                .isInstanceOf(BusinessException.class);
        var frozen = capture();
        var request = new TaskCreateRequest(); request.setAgentIds(List.of("a")); request.setTagIds(List.of(1L));
        assertThatThrownBy(() -> tx.execute(s -> service.lockTargets(request, 42L, frozen,
                mock(ClusterService.class), mock(TagService.class), hosts))).isInstanceOf(BusinessException.class);
    }
}
