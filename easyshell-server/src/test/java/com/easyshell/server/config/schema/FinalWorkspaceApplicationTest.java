package com.easyshell.server.config.schema;

import com.easyshell.server.ai.agent.AgentDefinition;
import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.model.entity.AiChatMessage;
import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.ai.repository.AiChatMessageRepository;
import com.easyshell.server.ai.usage.*;
import com.easyshell.server.hostsecurity.entity.HostSecurityFinding;
import com.easyshell.server.hostsecurity.model.HostSecurityConfidence;
import com.easyshell.server.hostsecurity.model.HostSecurityDisposition;
import com.easyshell.server.hostsecurity.model.HostSecurityFindingType;
import com.easyshell.server.hostsecurity.model.HostSecuritySeverity;
import com.easyshell.server.hostsecurity.repository.HostSecurityFindingRepository;
import db.support.FinalSchemaContract;
import jakarta.persistence.EntityManagerFactory;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import javax.sql.DataSource;
import java.time.Instant;
import java.util.UUID;
import static org.assertj.core.api.Assertions.assertThat;

/** Full production scan on the candidate schema; no team database or provider is mocked in. */
@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT,properties={
        "spring.datasource.url=jdbc:h2:mem:testdb;MODE=MySQL;DATABASE_TO_LOWER=TRUE",
        "spring.jpa.properties.hibernate.dialect=org.hibernate.dialect.H2Dialect",
        "spring.jpa.hibernate.ddl-auto=none"})
@ActiveProfiles({"test","workspace-final"})
@DirtiesContext
class FinalWorkspaceApplicationTest {
    @MockitoBean StringRedisTemplate redis;
    @Autowired ApplicationContext context;
    @Autowired EntityManagerFactory emf;
    @Autowired AiChatSessionRepository sessions;
    @Autowired AiChatMessageRepository messages;
    @Autowired ActualUsageService usage;
    @Autowired HostSecurityFindingRepository securityFindings;
    @Autowired DataSource dataSource;

    @Test void finalContextMapsOnlyCoreAndCanReadWriteChatWithoutLegacyColumns()throws Exception {
        assertThat(emf.getMetamodel().getEntities()).noneMatch(e->e.getJavaType().getPackageName().contains(".ai.team."));
        assertThat(emf.getMetamodel().entity(AiChatSession.class).getAttributes()).noneMatch(a->java.util.Set.of(
                "mode", "coordinatorParticipantId", "revision", "lastMessageSeq", "lastEventSeq",
                "teamSchemaVersion", "teamEnabledAt", "runtimeMode").contains(a.getName()));
        assertThat(emf.getMetamodel().entity(AiChatMessage.class).getAttributes()).noneMatch(a->a.getName().equals("topicId")||a.getName().equals("callId"));
        assertThat(emf.getMetamodel().entity(AgentDefinition.class).getAttributes()).noneMatch(a->a.getName().equals("maxIterations"));
        assertThat(emf.getMetamodel().getEntities()).extracting(e -> e.getName())
                .contains("HostSecurityScan", "HostSecurityScanTarget", "HostSecurityFinding",
                        "HostSecurityObservation", "HostSecurityStateEvent",
                        "HostSecurityScriptVersion", "HostSecurityScriptAttempt",
                        "HostSecurityNotification", "HostSecurityReport");
        for(String bean:new String[]{"teamService","teamExecutionQueries","teamToolCallQueries","teamWorkerLifecycle","teamToolRecovery","aiTeamCallRepository","aiTeamCredentialRepository","workflowSchemaConsistencyChecker"})
            assertThat(context.containsBean(bean)).as(bean).isFalse();
        assertThat(context.getBean(com.easyshell.server.service.DispatchProvenanceService.class)).isNotNull();
        assertThat(context.getBean(com.easyshell.server.ai.resource.ResourceAgentService.class)).isNotNull();
        String id=UUID.randomUUID().toString();
        var session=new AiChatSession();session.setId(id);session.setUserId(1L);session.setTitle("final proof");sessions.saveAndFlush(session);
        var message=new AiChatMessage();message.setSessionId(id);message.setRole("assistant");message.setContent("retained");messages.saveAndFlush(message);
        assertThat(sessions.findById(id)).isPresent();
        assertThat(messages.findById(message.getId())).isPresent();
        var from=Instant.parse("2026-11-16T00:00:00Z");
        assertThat(usage.read(new ActualUsageQuery(from,from.plusSeconds(3600),ActualUsageQuery.GroupBy.SESSION,null,null,id,0,20)).coverage()).isEqualTo("RECORDED_CHAT_ONLY");
        var finding=new HostSecurityFinding();
        finding.setFingerprint("a".repeat(64));finding.setAgentId("final-proof-host");finding.setGeneration(1L);
        finding.setSeverity(HostSecuritySeverity.LOW);finding.setType(HostSecurityFindingType.INFORMATION);
        finding.setConfidence(HostSecurityConfidence.CONFIRMED);finding.setDisposition(HostSecurityDisposition.OPEN);
        finding.setTitle("final schema finding");finding.setFirstSeenAt(java.time.LocalDateTime.now());
        finding.setLastSeenAt(java.time.LocalDateTime.now());finding.setCreatedBy(1L);
        var savedFinding = securityFindings.saveAndFlush(finding);
        assertThat(savedFinding.getId()).isNotNull();
        assertThat(securityFindings.findById(savedFinding.getId())).isPresent();
        try(var c=dataSource.getConnection()){assertThat(FinalSchemaContract.verifyCurrent(c)).isEmpty();}
    }
}
