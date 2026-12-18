package com.easyshell.server.service;

import com.easyshell.server.ai.resource.*;
import com.easyshell.server.ai.ops.AiOpsIncidentContext;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.dto.*;
import com.easyshell.server.repository.AgentRepository;
import com.easyshell.server.support.TemplateH2Database;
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
        var data = new DriverManagerDataSource(TemplateH2Database.newUrl(), "sa", "");
        jdbc = new JdbcTemplate(data);
        tx = new TransactionTemplate(new DataSourceTransactionManager(data));
        jdbc.update("INSERT INTO ai_chat_session(id,user_id,title,message_count) VALUES('session',42,'test',0)");
        for (String id : List.of("a", "z", "outside")) {
            jdbc.update("INSERT INTO agent(id,hostname,ip,status) VALUES(?,?,'192.0.2.2',1)", id, id);
            jdbc.update("INSERT INTO host_identity(agent_id,generation,active) VALUES(?,3,true)", id);
            jdbc.update("""
                    INSERT INTO resource_ai_agent(id,resource_type,resource_id,resource_generation,display_name,
                        template_key,archived,created_at) VALUES(?,'HOST',?,3,'test','resource-host',false,NOW(6))
                    """, "binding-" + id, id);
        }
        hosts = mock(HostAclService.class);
        when(hosts.isActiveGeneration(eq(42L), anyString(), eq(3L))).thenReturn(true);
        service = new DispatchProvenanceService(jdbc, new ClusterMembershipService(jdbc),
                new HostIdentityService(jdbc, mock(AgentRepository.class)), new ObjectMapper());
    }

    ResourceScope proof(String id) {
        return new ResourceScope("binding-" + id, ResourceType.HOST, id, 3, 42L, source.sourceIp(),
                List.of(new ResourceScope.HostTarget(id, 3)));
    }

    DispatchProvenance capture() {
        var selected = new DispatchSource.Selection(source, List.of(proof("z"), proof("a")), null);
        return tx.execute(s -> service.captureSelected(selected, 42L));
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
        jdbc.update("INSERT INTO agent(id,hostname,ip,status) VALUES('z','z','192.0.2.2',1)");
        jdbc.update("UPDATE resource_ai_agent SET archived=true WHERE resource_id='z'");
        assertThatThrownBy(() -> targets(frozen, "a")).isInstanceOf(BusinessException.class);
        jdbc.update("UPDATE ai_chat_session SET resource_agent_id='binding-a'");
        assertThatThrownBy(() -> targets(frozen, "a")).isInstanceOf(BusinessException.class);
        assertThatThrownBy(this::capture).isInstanceOfSatisfying(BusinessException.class,
                error -> assertThat(error.getErrorCode()).isEqualTo("DISPATCH_SCOPE_CHANGED"));
    }

    @Test void incidentSelectionRemainsBoundWhenBothTheIncidentAndStartDisappear() {
        var incidents = mock(AiOpsIncidentContext.class);
        service.setOperationsIncidents(incidents);
        var proofs = List.of(proof("a"));
        var expected = new DispatchSource.Selection(source, proofs, new DispatchProvenance.Incident(4, 2, 6, "first"));
        var ordinarySelection = new DispatchSource.Selection(source, proofs, null);
        jdbc.update("""
                INSERT INTO ai_ops_incident(id,plan_id,probe_id,probe_version,binding_version,actor_id,target,
                    agent_id,generation,status,session_id,trigger_json,latest_json,trend_json,started_at,updated_at)
                VALUES(6,4,1,1,1,42,'a','a',3,'FIRING','session','{}','{}','{}',NOW(6),NOW(6))
                """);
        assertThatThrownBy(() -> tx.execute(s -> service.captureSelected(expected, 42L)))
                .isInstanceOf(BusinessException.class);
        jdbc.update("""
                INSERT INTO ai_ops_start(session_id,plan_id,plan_version,incident_id,actor_id,status,run_id,trigger_kind)
                VALUES('session',4,2,6,42,'RUNNING','first','INCIDENT')
                """);
        assertThatThrownBy(() -> tx.execute(s -> service.captureSelected(expected, 42L)))
                .isInstanceOf(BusinessException.class);
        when(incidents.permitsChatOperation(expected, 42L)).thenReturn(true);
        assertThatThrownBy(() -> tx.execute(s -> service.captureSelected(ordinarySelection, 42L)))
                .isInstanceOf(BusinessException.class);
        var frozen = tx.execute(s -> service.captureSelected(expected, 42L));
        assertThat(frozen.incident()).isEqualTo(new DispatchProvenance.Incident(4, 2, 6, "first"));
        assertThat(targets(frozen, "a")).containsExactly(new TaskTargetSnapshot.Target("a", 3));
        jdbc.update("UPDATE ai_ops_start SET trigger_kind=NULL");
        assertThatThrownBy(() -> targets(frozen, "a")).isInstanceOf(BusinessException.class);
        jdbc.update("UPDATE ai_ops_start SET trigger_kind='INCIDENT',run_id='unrelated'");
        assertThatThrownBy(() -> tx.execute(s -> service.captureSelected(expected, 42L)))
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> targets(frozen, "a")).isInstanceOf(BusinessException.class);
        jdbc.update("DELETE FROM ai_ops_start");
        jdbc.update("DELETE FROM ai_ops_incident");
        assertThatThrownBy(() -> tx.execute(s -> service.captureSelected(expected, 42L)))
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> targets(frozen, "a")).isInstanceOf(BusinessException.class);
        jdbc.update("UPDATE ai_chat_session SET id='ops_incident_unrelated'");
        var plain = DispatchSource.chatSession("ops_incident_unrelated", source.sourceIp());
        var selection = new DispatchSource.Selection(plain, proofs, null);
        var ordinary = tx.execute(s -> service.captureSelected(selection, 42L));
        assertThat(ordinary.version()).isEqualTo(2);
        assertThat(ordinary.incident()).isNull();
        verify(incidents, never()).permitsChatOperation(eq(selection), any());
    }

    @Test void emptyProofsWrongActorIpAndSelectorsAreRejected() {
        assertThatThrownBy(() -> tx.execute(s -> service.captureSelected(new DispatchSource.Selection(source, List.of(), null), 42L)))
                .isInstanceOf(BusinessException.class);
        var proofs = List.of(proof("a"));
        assertThatThrownBy(() -> tx.execute(s -> service.captureSelected(new DispatchSource.Selection(source, proofs, null), 43L)))
                .isInstanceOf(BusinessException.class);
        var other = DispatchSource.chatSession("session", "192.0.2.2");
        assertThatThrownBy(() -> tx.execute(s -> service.captureSelected(new DispatchSource.Selection(other, proofs, null), 42L)))
                .isInstanceOf(BusinessException.class);
        var frozen = capture();
        var request = new TaskCreateRequest(); request.setAgentIds(List.of("a")); request.setTagIds(List.of(1L));
        assertThatThrownBy(() -> tx.execute(s -> service.lockTargets(request, 42L, frozen,
                mock(ClusterService.class), mock(TagService.class), hosts))).isInstanceOf(BusinessException.class);
    }
}
