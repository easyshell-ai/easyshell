package com.easyshell.server.hostsecurity;

import com.easyshell.server.ai.orchestrator.OrchestrationRun;
import com.easyshell.server.ai.risk.CommandRiskEngine;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.ai.service.AiChatRuns;
import com.easyshell.server.ai.service.AiChatSubmissionService;
import com.easyshell.server.ai.service.ChatSessionLinks;
import com.easyshell.server.ai.tool.WebFetchTool;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.easyshell.server.ai.tool.scope.ServerToolInvocation;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.hostsecurity.controller.FindingGenerationController;
import com.easyshell.server.hostsecurity.entity.HostSecurityFinding;
import com.easyshell.server.hostsecurity.model.FindingScriptRef;
import com.easyshell.server.hostsecurity.model.HostSecurityScriptCoverage;
import com.easyshell.server.hostsecurity.model.dto.HostSecurityScriptVersionCreateRequest;
import com.easyshell.server.hostsecurity.model.vo.HostSecurityScriptVersionVO;
import com.easyshell.server.hostsecurity.repository.HostSecurityFindingRepository;
import com.easyshell.server.hostsecurity.service.FindingGenerations;
import com.easyshell.server.hostsecurity.service.FindingGenerations.Status;
import com.easyshell.server.hostsecurity.service.HostSecurityAccess;
import com.easyshell.server.hostsecurity.service.HostSecurityEditHistory;
import com.easyshell.server.hostsecurity.service.HostSecurityScriptService;
import com.easyshell.server.model.entity.Job;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.repository.AgentRepository;
import com.easyshell.server.repository.JobRepository;
import com.easyshell.server.security.ActiveUser;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.service.AuditLogService;
import com.easyshell.server.service.HostIdentityService;
import com.easyshell.server.service.TaskService;
import com.easyshell.server.support.TemplateH2Database;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.persistence.autoconfigure.EntityScan;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;

import static com.easyshell.server.hostsecurity.model.HostSecurityScriptKind.REMEDIATE;
import static com.easyshell.server.hostsecurity.model.HostSecurityScriptKind.VERIFY;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

@DataJpaTest(showSql = false, properties = {"spring.jpa.hibernate.ddl-auto=none", "spring.flyway.enabled=false",
        "spring.jpa.properties.hibernate.dialect=org.hibernate.dialect.H2Dialect"})
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ContextConfiguration(classes = FindingGenerationsTest.Config.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class FindingGenerationsTest {
    @Configuration
    @EnableAutoConfiguration
    @EntityScan(basePackageClasses = {HostSecurityFinding.class, Job.class})
    @EnableJpaRepositories(basePackageClasses = HostSecurityFindingRepository.class)
    @Import({FindingGenerations.class, HostSecurityScriptService.class, HostSecurityEditHistory.class, HostSecurityAccess.class})
    static class Config {
        @Bean ObjectMapper json() { return new ObjectMapper(); }
    }

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        String url = TemplateH2Database.newUrl(";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
        registry.add("spring.datasource.url", () -> url);
        registry.add("spring.datasource.username", () -> "sa");
        registry.add("spring.datasource.password", () -> "");
        registry.add("spring.datasource.driver-class-name", () -> "org.h2.Driver");
    }

    @Autowired JdbcTemplate jdbc;
    @Autowired PlatformTransactionManager manager;
    @Autowired FindingGenerations generations;
    @Autowired HostSecurityScriptService versions;
    @Autowired HostSecurityAccess access;
    @MockitoBean LiteUserAccess users;
    @MockitoBean AuditLogService audit;
    @MockitoBean TaskService tasks;
    @MockitoBean JobRepository jobs;
    @MockitoBean CommandRiskEngine risks;
    @MockitoBean SensitiveDataFilter filter;
    @MockitoBean WebFetchTool fetch;
    @MockitoBean HostIdentityService identities;

    private static final ActiveUser OWNER = new ActiveUser(7L, "owner");
    private static final FindingScriptRef REF = new FindingScriptRef(42, "host", 3, VERIFY, 7);
    private static final AiChatSubmissionService.Result ACCEPTED =
            new AiChatSubmissionService.Result("ASSOCIATED", false, "first", "root", null);

    @BeforeEach
    void setup() {
        for (String table : List.of("host_security_script_generation", "host_security_script_version",
                "host_security_finding", "ai_chat_run_snapshot", "ai_chat_run_attempt", "ai_chat_turn",
                "ai_chat_session", "agent", "host_identity")) jdbc.update("DELETE FROM " + table);
        jdbc.update("INSERT INTO agent(id,status,hostname,ip) VALUES('host',1,'host','192.0.2.1')");
        jdbc.update("INSERT INTO host_identity(agent_id,generation,active) VALUES('host',3,1)");
        jdbc.update("""
                INSERT INTO host_security_finding(id,fingerprint,agent_id,generation,severity,type,confidence,
                    title,first_seen_at,last_seen_at,created_by)
                VALUES(42,?,'host',3,'LOW','INFORMATION','CONFIRMED','fixture',NOW(),NOW(),7)
                """, "a".repeat(64));
        jdbc.update("INSERT INTO ai_chat_session(id,user_id,title,message_count) VALUES('root',7,'fixture',0)");
        jdbc.update("""
                INSERT INTO ai_chat_turn(id,session_id,user_id,status,active_run_id)
                VALUES('turn','root',7,'RUNNING','first')
                """);
        attempt("first", 1);
        var user = new User();
        user.setId(OWNER.id());
        user.setUsername(OWNER.username());
        when(users.requireActive(OWNER.id())).thenReturn(user);
    }

    @AfterEach
    void noDispatch() {
        verifyNoInteractions(tasks, jobs, risks, fetch);
    }

    private void attempt(String runId, int number) {
        jdbc.update("""
                INSERT INTO ai_chat_run_attempt(run_id,turn_id,session_id,attempt_no,status)
                VALUES(?,'turn','root',?,'RUNNING')
                """, runId, number);
        jdbc.update("""
                INSERT INTO ai_chat_run_snapshot(run_id,session_id,status,oldest_sequence,latest_sequence,
                    content,content_truncated,events_json,finished) VALUES(?,'root','RUNNING',1,0,'',FALSE,'[]',FALSE)
                """, runId);
    }

    private void bind() {
        new TransactionTemplate(manager).executeWithoutResult(tx -> FindingGenerations.bind(jdbc, REF, "root", "first"));
    }

    private void end(String runId, String status) {
        jdbc.update("UPDATE ai_chat_run_snapshot SET status=?,finished=TRUE WHERE run_id=?", status, runId);
        jdbc.update("UPDATE ai_chat_run_attempt SET status=?,finished_at=NOW() WHERE run_id=?", status, runId);
        jdbc.update("UPDATE ai_chat_turn SET status=?,active_run_id=NULL,finished_at=NOW() WHERE id='turn'", status);
    }

    private static HostSecurityScriptVersionCreateRequest request() {
        var request = new HostSecurityScriptVersionCreateRequest();
        request.setKind(VERIFY);
        request.setCoverage(HostSecurityScriptCoverage.FINDING);
        request.setContent("[inert fixture]");
        return request;
    }

    private HostSecurityScriptVersionVO save(String runId) {
        var run = new OrchestrationRun(runId);
        run.bindSession("root", null);
        var context = new AiToolContext(7L, "ip", "root", new AiToolContext.Global())
                .withLinks(ChatSessionLinks.forGeneration(REF));
        String invocation = run.newToolInvocationId();
        return run.call(() -> ServerToolInvocation.call(invocation, context, "saveSecurityFindingScript",
                () -> versions.createGeneratedVersion(REF, request(), OWNER, "ip", "root", runId, invocation)));
    }

    @Test
    void rejectsWrongOwnerInstallationAndNonInitialAttemptsAtAdmission() {
        jdbc.update("UPDATE ai_chat_session SET user_id=8");
        assertThatThrownBy(this::bind).isInstanceOf(BusinessException.class);
        jdbc.update("UPDATE ai_chat_session SET user_id=7");
        jdbc.update("UPDATE host_identity SET generation=4");
        assertThatThrownBy(this::bind).isInstanceOf(BusinessException.class);
        jdbc.update("UPDATE host_identity SET generation=3");
        jdbc.update("UPDATE agent SET lifecycle_state='DELETING'");
        assertThatThrownBy(this::bind).isInstanceOf(BusinessException.class);
        jdbc.update("UPDATE agent SET lifecycle_state=NULL");
        jdbc.update("UPDATE ai_chat_run_attempt SET attempt_no=2");
        assertThatThrownBy(this::bind).isInstanceOf(BusinessException.class);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM host_security_script_generation", Integer.class)).isZero();
    }

    @Test
    void receiptFollowsSuccessorButAlwaysReturnsTheFirstRunAndNeverTheNewestManualVersion() {
        bind();
        jdbc.update("UPDATE ai_chat_turn SET status='WAITING_QUESTION'");
        jdbc.update("UPDATE ai_chat_run_attempt SET status='SUSPENDED'");
        jdbc.update("UPDATE ai_chat_run_snapshot SET status='WAITING_INPUT',finished=TRUE");
        assertThat(generations.outcome(REF, ACCEPTED).status()).isEqualTo(Status.WAITING_INPUT);
        attempt("next", 2);
        jdbc.update("UPDATE ai_chat_turn SET status='RUNNING',active_run_id='next'");
        assertThatThrownBy(() -> save("first")).isInstanceOf(BusinessException.class);
        var saved = save("next");
        assertThatThrownBy(() -> save("next")).isInstanceOf(BusinessException.class);
        assertThat(versions.versions(42L)).hasSize(1);
        assertThat(generations.outcome(REF, ACCEPTED).receipt()).isNull();
        end("next", "COMPLETED");
        versions.createVersion(42L, request(), OWNER, "ip");
        var receipt = new FindingGenerations.Receipt(saved.id(), 42, VERIFY, 1, saved.sha256());
        var expected = new FindingGenerations.Outcome(42, VERIFY, "root", "first", Status.COMPLETED, receipt);
        var submissions = mock(AiChatSubmissionService.class);
        var controller = new FindingGenerationController(access, new HostIdentityService(jdbc, mock(AgentRepository.class)),
                submissions, generations);
        var http = new MockHttpServletRequest();
        String key = "generation-replay-key";
        when(submissions.submitGeneration(REF, key, http.getRemoteAddr())).thenReturn(ACCEPTED);
        when(submissions.lookupGeneration(7L, key)).thenReturn(ACCEPTED);
        assertThat(controller.submit(42L, VERIFY, key, OWNER, http).getData()).isEqualTo(expected);
        assertThat(controller.lookup(42L, VERIFY, key, OWNER).getData()).isEqualTo(expected);
        assertThatThrownBy(() -> controller.lookup(42L, REMEDIATE, key, OWNER)).isInstanceOf(BusinessException.class);
        jdbc.update("UPDATE host_security_script_generation SET sha256=?", "f".repeat(64));
        assertThat(generations.outcome(REF, ACCEPTED).receipt()).isNull();
    }

    @Test
    void lookupRejectsCrossTargetOrMismatchedSubmissionAndSaveRequiresTheLiveInstallation() {
        bind();
        for (var other : List.of(new FindingScriptRef(42, "host", 3, VERIFY, 8),
                new FindingScriptRef(43, "host", 3, VERIFY, 7), new FindingScriptRef(42, "other", 3, VERIFY, 7),
                new FindingScriptRef(42, "host", 4, VERIFY, 7))) {
            assertThatThrownBy(() -> generations.outcome(other, ACCEPTED)).isInstanceOf(BusinessException.class);
        }
        var foreign = new AiChatRuns.Snapshot("first", "other", "COMPLETED", 1, 0, "", false, List.of(), "PERSISTENT");
        var mismatched = new AiChatSubmissionService.Result("ASSOCIATED", false, "first", "root", foreign);
        assertThat(generations.outcome(REF, mismatched))
                .isEqualTo(new FindingGenerations.Outcome(42, VERIFY, null, null, Status.UNKNOWN, null));
        jdbc.update("UPDATE host_identity SET generation=4");
        assertThatThrownBy(() -> save("first")).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> generations.outcome(REF, ACCEPTED)).isInstanceOf(BusinessException.class);
        assertThat(versions.versions(42L)).isEmpty();
    }

    @Test
    void inFlightStopAfterFlushRollsBackVersionDeactivationAndReceipt() {
        bind();
        var original = versions.createVersion(42L, request(), OWNER, "ip");
        clearInvocations(audit);
        doAnswer(call -> {
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM host_security_script_version", Integer.class)).isEqualTo(2);
            OrchestrationRun.current().markStoppedByUser();
            return null;
        }).when(audit).logSync(anyLong(), anyString(), anyString(), anyString(), anyString(), anyString(), anyString(), anyString());
        assertThatThrownBy(() -> save("first")).isInstanceOf(BusinessException.class);
        verify(audit).logSync(anyLong(), anyString(), anyString(), anyString(), anyString(), anyString(), anyString(), anyString());
        assertThat(versions.versions(42L)).singleElement().satisfies(v -> {
            assertThat(v.id()).isEqualTo(original.id());
            assertThat(v.active()).isTrue();
        });
        assertThat(jdbc.queryForObject("SELECT version_id FROM host_security_script_generation", Long.class)).isNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {"FAILED", "CANCELLED", "UNKNOWN"})
    void unsuccessfulTurnsCannotPublishTheirSavedVersionOrAcceptLateResults(String status) {
        bind();
        save("first");
        end("first", status);
        var outcome = generations.outcome(REF, ACCEPTED);
        assertThat(outcome.status()).isEqualTo(Status.valueOf(status));
        assertThat(outcome.receipt()).isNull();
        assertThatThrownBy(() -> save("first")).isInstanceOf(BusinessException.class);
    }

    @Test
    void nonFinalSnapshotCannotCloseTurnAndCompletionAloneIsNotASave() {
        bind();
        jdbc.update("UPDATE ai_chat_run_snapshot SET status='STOPPING'");
        assertThatThrownBy(() -> save("first")).isInstanceOf(BusinessException.class);
        assertThat(generations.outcome(REF, ACCEPTED).status()).isEqualTo(Status.RUNNING);
        versions.createVersion(42L, request(), OWNER, "ip");
        end("first", "COMPLETED");
        assertThat(generations.outcome(REF, ACCEPTED))
                .isEqualTo(new FindingGenerations.Outcome(42, VERIFY, "root", "first", Status.COMPLETED, null));
    }
}
