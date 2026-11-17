package com.easyshell.server.service;

import com.easyshell.server.ai.model.vo.RiskAssessment;
import com.easyshell.server.ai.resource.*;
import com.easyshell.server.ai.risk.*;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.dto.*;
import com.easyshell.server.model.entity.*;
import com.easyshell.server.repository.*;
import com.easyshell.server.security.*;
import com.easyshell.server.service.impl.*;
import com.easyshell.server.websocket.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.*;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.*;
import org.springframework.transaction.support.TransactionTemplate;
import java.util.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Actual unique gate and normal confirmation endpoint; no resource-specific confirm shortcut. */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ActiveProfiles("test")
@TestPropertySource(properties = "spring.datasource.url=jdbc:h2:mem:resource_dispatch;DB_CLOSE_DELAY=-1;MODE=MySQL")
@Import({TaskServiceImpl.class, TaskCounterService.class, DispatchConfirmationService.class,
        DispatchConfirmationFailureAudit.class, DispatchProvenanceService.class, ClusterMembershipService.class,
        TaskTargetSnapshotRepository.class, ResourceDispatchIntegrationTest.Config.class})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class ResourceDispatchIntegrationTest {
    @TestConfiguration static class Config {
        @Bean ObjectMapper mapper() { return new ObjectMapper(); }
        @Bean DispatchConfirmationHmac signatures() { return new DispatchConfirmationHmac(Base64.getEncoder().encodeToString(new byte[32])); }
    }
    @Autowired TaskService service;
    @Autowired JdbcTemplate jdbc;
    @Autowired TaskRepository tasks;
    @Autowired JobRepository jobs;
    @Autowired DispatchConfirmationRepository confirmations;
    @Autowired PlatformTransactionManager transactions;
    @MockitoBean ScriptAccess scripts;
    @MockitoBean HostIdentityService identities;
    @MockitoBean HostAclService hosts;
    @MockitoBean ClusterService clusters;
    @MockitoBean TagService tags;
    @MockitoBean CommandRiskEngine risks;
    @MockitoBean SensitiveDataFilter filter;
    @MockitoBean LiteUserAccess users;
    @MockitoBean AuditLogService audit;
    @MockitoBean AgentWebSocketHandler socket;
    @MockitoBean TaskLogWebSocketHandler taskSocket;
    @MockitoBean UserSessionAccess userSessions;
    @MockitoBean AgentConnectionFence connectionFence;
    @MockitoBean JobSendLedger sendLedger;
    String binding, session, host;
    long cluster;

    @BeforeEach void setup() {
        binding = UUID.randomUUID().toString(); session = UUID.randomUUID().toString(); host = "host_" + UUID.randomUUID();
        cluster = Math.abs(UUID.randomUUID().getMostSignificantBits() % 1000000000) + 1;
        var user = new User(); user.setId(42L); user.setUsername("alice");
        when(users.requireActive(42L)).thenReturn(user);
        when(risks.assessScript(anyString())).thenReturn(RiskAssessment.of(RiskLevel.HIGH, List.of()));
        when(filter.filter(anyString())).thenAnswer(i -> i.getArgument(0));
        when(identities.lock(host)).thenReturn(new HostIdentityService.Identity(host, 7, true));
        when(hosts.allowedForGeneration(eq(42L), eq(host), eq(7L), any())).thenReturn(true);
        when(socket.dispatchJob(eq(host),any(),anyString(),anyInt(),eq(7L),eq(true)))
                .thenReturn(AgentWebSocketHandler.DispatchOutcome.SENT);
        jdbc.update("INSERT INTO agent(id,hostname,ip,status) VALUES(?,?,?,1)",host,host,"192.0.2.10");
        jdbc.update("INSERT INTO cluster(id,name,membership_revision) VALUES(?,?,9)",cluster,"synthetic_"+cluster);
        jdbc.update("INSERT INTO cluster_agent(cluster_id,agent_id) VALUES(?,?)",cluster,host);
        jdbc.update("INSERT INTO resource_ai_agent(id,resource_type,resource_id,resource_generation,display_name,template_key,archived,created_at) VALUES(?,'CLUSTER',?,0,'synthetic','resource-cluster',false,CURRENT_TIMESTAMP)",binding,Long.toString(cluster));
        jdbc.update("INSERT INTO ai_chat_session(id,user_id,title,resource_agent_id,message_count,mode,revision,last_message_seq,last_event_seq,runtime_mode) "
                + "VALUES(?,42,'synthetic',?,0,'DIRECT',0,0,0,'ROOT_ONLY')",session,binding);
    }
    ResourceScope scope() { return new ResourceScope(binding,ResourceType.CLUSTER,Long.toString(cluster),0,42L,"192.0.2.1",
            List.of(new ResourceScope.HostTarget(host,7)),9); }
    TaskCreateRequest request() { var r = new TaskCreateRequest(); r.setName("synthetic"); r.setScriptContent("synthetic high");
        r.setAgentIds(List.of(host)); r.setTimeoutSeconds(60); return r; }
    Task submit() { return service.submitForConfirmation(request(),42L,"ai_team","192.0.2.1",
            DispatchSource.chatSession(session,"192.0.2.1"),scope()); }

    @Test void ordinaryConfirmationRestoresSignedProvenanceAndCannotUseGlobalEvidencePath() {
        var pending = submit();
        var c = confirmations.findByPendingTaskId(pending.getId()).orElseThrow();
        assertThat(c.getSignatureVersion()).isEqualTo(2);
        assertThat(new DispatchProvenanceCodec().decode(c.getProvenanceJson()).resourceScope()).isEqualTo(scope());
        assertThatThrownBy(() -> service.createAndDispatch(request(),42L,DispatchAuthority.HUMAN_APPROVED,
                "dispatch_confirmation:"+c.getId())).isInstanceOf(BusinessException.class);
        var actual = service.confirmExecution(pending.getId(),42L);
        assertThat(actual.getProvenanceJson()).isEqualTo(c.getProvenanceJson());
        assertThat(jobs.findByTaskId(actual.getId())).hasSize(1);
        assertThat(jobs.findByTaskId(actual.getId()).get(0).getTargetGeneration()).isEqualTo(7);
        assertThat(jobs.findByTaskId(actual.getId()).get(0).isBoundRequired()).isTrue();
        verify(socket).dispatchJob(eq(host),any(),anyString(),eq(60),eq(7L),eq(true));
        assertThat(confirmations.findByPendingTaskId(pending.getId()).orElseThrow().getConsumedAt()).isNotNull();
        assertThatThrownBy(() -> service.confirmExecution(pending.getId(),42L)).isInstanceOf(BusinessException.class);
    }

    @Test void lowUsesSameScopeChecksAndNeverFallsBackWhenBindingOrRevisionIsMissing() {
        when(risks.assessScript(anyString())).thenReturn(RiskAssessment.of(RiskLevel.LOW,List.of()));
        var source = DispatchSource.chatSession(session,"192.0.2.1");
        assertThatThrownBy(() -> service.createAndDispatch(request(),42L,source,null)).isInstanceOf(BusinessException.class);
        var outside=request(); outside.setAgentIds(List.of("outside"));
        assertThatThrownBy(() -> service.createAndDispatch(outside,42L,source,scope())).isInstanceOf(BusinessException.class);
        jdbc.update("UPDATE cluster SET membership_revision=10 WHERE id=?",cluster);
        long count=tasks.count();
        assertThatThrownBy(() -> service.createAndDispatch(request(),42L,source,scope())).isInstanceOf(BusinessException.class);
        assertThat(tasks.count()).isEqualTo(count);
        verify(socket,never()).dispatchJob(anyString(),any(),anyString(),anyInt(),anyLong(),anyBoolean());
    }

    @Test void abaAndGenerationChangeRejectNormalConfirmationWithoutConsumingEvidence() {
        var pending=submit();
        var tx=new TransactionTemplate(transactions);
        tx.executeWithoutResult(s -> {
            jdbc.update("DELETE FROM cluster_agent WHERE cluster_id=? AND agent_id=?",cluster,host);
            jdbc.update("UPDATE cluster SET membership_revision=10 WHERE id=?",cluster);
        });
        tx.executeWithoutResult(s -> {
            jdbc.update("INSERT INTO cluster_agent(cluster_id,agent_id) VALUES(?,?)",cluster,host);
            jdbc.update("UPDATE cluster SET membership_revision=11 WHERE id=?",cluster);
        });
        assertThatThrownBy(() -> service.confirmExecution(pending.getId(),42L)).isInstanceOf(BusinessException.class);
        var c=confirmations.findByPendingTaskId(pending.getId()).orElseThrow();
        assertThat(c.getStatus()).isEqualTo("pending"); assertThat(c.getConsumedAt()).isNull();
        verify(socket,never()).dispatchJob(anyString(),any(),anyString(),anyInt(),anyLong(),anyBoolean());
    }

    private List<ResourceScope> hostProofs() {
        session = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO ai_chat_session(id,user_id,title,resource_agent_id,message_count,mode,revision,last_message_seq,last_event_seq,runtime_mode) "
                + "VALUES(?,42,'selected hosts',NULL,0,'DIRECT',0,0,0,'ROOT_ONLY')", session);
        var proofs = new ArrayList<ResourceScope>();
        for (String id : List.of(host, "second_" + session)) {
            if (!id.equals(host)) {
                jdbc.update("INSERT INTO agent(id,hostname,ip,status) VALUES(?,?,?,1)", id, id, "192.0.2.11");
                when(identities.lock(id)).thenReturn(new HostIdentityService.Identity(id, 7, true));
                when(hosts.allowedForGeneration(eq(42L), eq(id), eq(7L), any())).thenReturn(true);
            }
            String resource = UUID.randomUUID().toString();
            jdbc.update("INSERT INTO resource_ai_agent(id,resource_type,resource_id,resource_generation,display_name,template_key,archived,created_at) VALUES(?,'HOST',?,7,'synthetic','resource-host',false,CURRENT_TIMESTAMP)", resource, id);
            proofs.add(new ResourceScope(resource, ResourceType.HOST, id, 7, 42L, "192.0.2.1",
                    List.of(new ResourceScope.HostTarget(id, 7))));
        }
        return proofs;
    }

    @Test void selectedConfirmationUsesUniqueGateRetainsAllProofsAndConsumesOnlyOnce() {
        var proofs = hostProofs();
        var source = DispatchSource.chatSession(session, "192.0.2.1");
        assertThatThrownBy(() -> service.createAndDispatchSelected(request(), 42L, source, proofs))
                .isInstanceOf(BusinessException.class);
        var pending = service.submitForConfirmationSelected(request(), 42L, "ai", "192.0.2.1", source, proofs);
        var actual = service.confirmExecution(pending.getId(), 42L);
        var saved = new DispatchProvenanceCodec().decode(actual.getProvenanceJson());
        assertThat(saved.mode()).isEqualTo(DispatchProvenance.Mode.HOST_SELECTION);
        assertThat(saved.resourceProofs()).containsExactlyInAnyOrderElementsOf(proofs);
        assertThat(jobs.findByTaskId(actual.getId())).hasSize(1);
        assertThat(jobs.findByTaskId(actual.getId()).get(0).isBoundRequired()).isTrue();
        assertThat(confirmations.findByPendingTaskId(pending.getId()).orElseThrow().getConsumedAt()).isNotNull();
        assertThatThrownBy(() -> service.confirmExecution(pending.getId(), 42L)).isInstanceOf(BusinessException.class);
        verify(socket, times(1)).dispatchJob(eq(host), any(), anyString(), eq(60), eq(7L), eq(true));
    }

    @Test void changedUnexecutedSelectionGenerationDoesNotConsumeConfirmationOrSend() {
        var proofs = hostProofs();
        var pending = service.submitForConfirmationSelected(request(), 42L, "ai", "192.0.2.1",
                DispatchSource.chatSession(session, "192.0.2.1"), proofs);
        String second = proofs.get(1).resourceId();
        when(identities.lock(second)).thenReturn(new HostIdentityService.Identity(second, 8, true));
        long count = tasks.count();
        assertThatThrownBy(() -> service.confirmExecution(pending.getId(), 42L)).isInstanceOf(BusinessException.class);
        assertThat(tasks.count()).isEqualTo(count);
        var c = confirmations.findByPendingTaskId(pending.getId()).orElseThrow();
        assertThat(c.getStatus()).isEqualTo("pending");
        assertThat(c.getConsumedAt()).isNull();
        verify(socket, never()).dispatchJob(anyString(), any(), anyString(), anyInt(), anyLong(), anyBoolean());
    }

    @Test void resourceAuditFailureRollsBackEvidenceTaskJobsAndSends() {
        var pending=submit(); long count=tasks.count(), jobCount=jobs.count();
        doThrow(new IllegalStateException("synthetic audit failure")).when(audit).logSync(eq(42L),anyString(),
                eq("DISPATCH_CONFIRMATION_APPROVE"),anyString(),anyString(),anyString(),isNull(),eq("success"));
        assertThatThrownBy(() -> service.confirmExecution(pending.getId(),42L)).isInstanceOf(IllegalStateException.class);
        assertThat(tasks.count()).isEqualTo(count); assertThat(jobs.count()).isEqualTo(jobCount);
        assertThat(confirmations.findByPendingTaskId(pending.getId()).orElseThrow().getConsumedAt()).isNull();
        verify(socket,never()).dispatchJob(anyString(),any(),anyString(),anyInt(),anyLong(),anyBoolean());
    }
}
