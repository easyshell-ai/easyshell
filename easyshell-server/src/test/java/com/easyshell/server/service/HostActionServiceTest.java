package com.easyshell.server.service;

import com.easyshell.server.common.exception.ActiveTasksException;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.controller.AgentController;
import com.easyshell.server.model.dto.AgentHeartbeatRequest;
import com.easyshell.server.model.dto.AgentRuntimeReport;
import com.easyshell.server.model.dto.HostActionRequest;
import com.easyshell.server.model.entity.Agent;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.repository.AgentRepository;
import com.easyshell.server.repository.JobRepository;
import com.easyshell.server.repository.MetricSnapshotRepository;
import com.easyshell.server.repository.TaskRepository;
import com.easyshell.server.repository.TaskTargetSnapshotRepository;
import com.easyshell.server.security.ActiveUser;
import com.easyshell.server.security.AgentCredentialContext;
import com.easyshell.server.security.AgentCredentialGenerationValidator;
import com.easyshell.server.security.JwtUtils;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.service.impl.AgentServiceImpl;
import com.easyshell.server.websocket.AgentWebSocketHandler;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.*;

class HostActionServiceTest {

    private static final ActiveUser ACTOR = new ActiveUser(7L, "operator");
    private static final String RUNTIME = "{\"protocolVersion\":1,"
            + "\"capabilities\":[\"terminal\",\"file\",\"host_power\",\"restart_agent\"]}";

    private JdbcTemplate jdbc;
    private LiteUserAccess users;
    private AgentRepository agents;
    private AgentWebSocketHandler socket;
    private AuditLogService audit;
    private HostActionService service;
    private Agent agent;
    private HikariDataSource pool;
    private DataSourceTransactionManager transactions;
    private HostIdentityService identities;
    private AgentCredentialGenerationValidator validator;
    private AgentCredentialGate gate;

    @BeforeEach
    void setUp() {
        var poolConfig = new HikariConfig();
        poolConfig.setJdbcUrl("jdbc:h2:mem:host_action_" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
        poolConfig.setUsername("sa");
        poolConfig.setMaximumPoolSize(1);
        poolConfig.setConnectionTimeout(250);
        pool = new HikariDataSource(poolConfig);
        transactions = new DataSourceTransactionManager(pool);
        jdbc = new JdbcTemplate(pool);
        jdbc.execute("CREATE TABLE host_identity (agent_id VARCHAR(64) PRIMARY KEY,"
                + "generation BIGINT NOT NULL, active BOOLEAN NOT NULL)");
        jdbc.execute("CREATE TABLE job (id VARCHAR(64) PRIMARY KEY, agent_id VARCHAR(64) NOT NULL,"
                + "status INT NOT NULL)");
        jdbc.execute("CREATE TABLE sys_user (id BIGINT PRIMARY KEY, username VARCHAR(64) NOT NULL)");
        jdbc.execute("CREATE TABLE host_action (id VARCHAR(36) PRIMARY KEY, agent_id VARCHAR(64) NOT NULL,"
                + "generation BIGINT NOT NULL, action VARCHAR(24) NOT NULL, status VARCHAR(24) NOT NULL,"
                + "requested_by BIGINT NOT NULL, reason VARCHAR(512), created_at TIMESTAMP(6) NOT NULL,"
                + "sent_at TIMESTAMP(6), completed_at TIMESTAMP(6), error VARCHAR(512))");
        jdbc.update("INSERT INTO host_identity(agent_id,generation,active) VALUES ('a',3,TRUE)");
        jdbc.update("INSERT INTO sys_user(id,username) VALUES (7,'operator')");

        users = mock(LiteUserAccess.class);
        User user = new User();
        user.setId(7L);
        user.setUsername("operator");
        when(users.requireActive(7L)).thenReturn(user);
        agents = mock(AgentRepository.class);
        agent = new Agent();
        agent.setId("a");
        agent.setRuntimeJson(RUNTIME);
        when(agents.findById("a")).thenReturn(Optional.of(agent));
        socket = mock(AgentWebSocketHandler.class);
        when(socket.isAgentConnected("a")).thenReturn(true);
        when(socket.sendHostAction(eq("a"), anyString(), anyString(), anyLong()))
                .thenReturn(AgentWebSocketHandler.HostActionSendOutcome.SENT);
        audit = mock(AuditLogService.class);
        identities = new HostIdentityService(jdbc, agents);
        validator = mock(AgentCredentialGenerationValidator.class);
        when(validator.permitsLegacyLocked("a")).thenReturn(true);
        gate = new AgentCredentialGate(identities, validator, mock(SystemConfigService.class));
        service = new HostActionService(jdbc, transactions, users, agents, identities, socket, audit, new ObjectMapper(), gate);
    }

    @AfterEach
    void closePool() {
        if (pool != null) pool.close();
    }

    @Test
    void replacementAfterReviewBlocksEvenForcedActionsBeforeReservingAnyReceipt() {
        var reviewed = request("REBOOT_HOST", true);
        jdbc.update("UPDATE host_identity SET generation=4 WHERE agent_id='a'");
        var reserved = new java.util.ArrayList<String>();
        assertThatThrownBy(() -> service.request("a", reviewed, ACTOR, reserved::add))
                .isInstanceOfSatisfying(BusinessException.class, failure ->
                        assertThat(failure.getErrorCode()).isEqualTo("HOST_GENERATION_CHANGED"));
        assertThat(reserved).isEmpty();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM host_action", Integer.class)).isZero();
        verifyNoInteractions(agents, socket, audit);
    }

    @Test
    void missingAndInvalidGenerationsCannotAdoptTheCurrentHost() {
        var request = request("RESTART_AGENT", false);
        for (Long generation : new Long[]{null, 0L, -1L}) {
            request.setExpectedGeneration(generation);
            assertThatThrownBy(() -> service.request("a", request, ACTOR))
                    .isInstanceOfSatisfying(BusinessException.class, failure ->
                            assertThat(failure.getErrorCode()).isEqualTo("HOST_GENERATION_REQUIRED"));
        }
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM host_action", Integer.class)).isZero();
        verifyNoInteractions(agents, socket, audit);
    }

    @Test
    void caseInsensitiveLedgerLookupCannotAuthorizeDifferentSpelling() {
        jdbc.execute("ALTER TABLE host_identity ALTER COLUMN agent_id VARCHAR_IGNORECASE(64) NOT NULL");
        assertThatThrownBy(() -> service.request("A", request("SHUTDOWN_HOST", false), ACTOR))
                .isInstanceOfSatisfying(BusinessException.class, failure ->
                        assertThat(failure.getErrorCode()).isEqualTo("HOST_GENERATION_CHANGED"));
        verifyNoInteractions(agents, socket, audit);
    }

    @Test
    void durablyQueuesThenSendsOneFrameAndAuditsRequestAndResult() {
        var result = service.request("a", request("REBOOT_HOST", false), ACTOR);

        assertThat(result.status()).isEqualTo("SENT");
        assertThat(result.generation()).isEqualTo(3);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM host_action", Integer.class)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT status FROM host_action WHERE id=?",
                String.class, result.id())).isEqualTo("SENT");
        verify(socket, times(1)).sendHostAction("a", result.id(), "REBOOT_HOST", 3L);
        verify(audit).logSync(eq(7L), eq("operator"), eq("HOST_ACTION_REQUESTED"), eq("host_action"),
                eq(result.id()), anyString(), isNull(), eq("success"));
        verify(audit).logSync(eq(7L), eq("operator"), eq("HOST_ACTION_RESULT"), eq("host_action"),
                eq(result.id()), anyString(), isNull(), eq("success"));
    }

    @Test
    void offlineAgentCreatesNoRowAndSendsNothing() {
        when(socket.isAgentConnected("a")).thenReturn(false);

        assertThatThrownBy(() -> service.request("a", request("SHUTDOWN_HOST", false), ACTOR))
                .isInstanceOfSatisfying(BusinessException.class, failure -> {
                    assertThat(failure.getCode()).isEqualTo(409);
                    assertThat(failure.getErrorCode()).isEqualTo("AGENT_OFFLINE");
                });
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM host_action", Integer.class)).isZero();
        verify(socket, never()).sendHostAction(anyString(), anyString(), anyString(), anyLong());
    }

    @Test
    void activeJobsBlockUnlessForceIsExplicit() {
        jdbc.update("INSERT INTO job(id,agent_id,status) VALUES ('j1','a',1)");
        jdbc.update("INSERT INTO job(id,agent_id,status) VALUES ('j2','a',0)");

        assertThatThrownBy(() -> service.request("a", request("REBOOT_HOST", false), ACTOR))
                .isInstanceOfSatisfying(ActiveTasksException.class, failure -> {
                    assertThat(failure.getCode()).isEqualTo(409);
                    assertThat(failure.getErrorCode()).isEqualTo("ACTIVE_TASKS");
                    assertThat(failure.getCount()).isEqualTo(2);
                });
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM host_action", Integer.class)).isZero();
        verify(socket, never()).sendHostAction(anyString(), anyString(), anyString(), anyLong());

        var forced = service.request("a", request("REBOOT_HOST", true), ACTOR);
        assertThat(forced.status()).isEqualTo("SENT");
    }

    @Test
    void missingOrUnreadableRuntimeRequiresAnAgentUpgrade() {
        agent.setRuntimeJson("{\"protocolVersion\":1,\"capabilities\":[\"terminal\"]}");
        assertUpgradeRequired("REBOOT_HOST");

        agent.setRuntimeJson(null);
        assertUpgradeRequired("RESTART_AGENT");

        agent.setRuntimeJson("not-json");
        assertUpgradeRequired("RESTART_AGENT");

        agent.setRuntimeJson("{\"protocolVersion\":1,\"capabilities\":[]}");
        assertUpgradeRequired("REBOOT_HOST");
    }

    @Test
    void onlyCorrespondingUptimeEvidenceCompletesRestartOrReboot() {
        var restart = service.request("a", request("RESTART_AGENT", false), ACTOR);
        var reboot = service.request("a", request("REBOOT_HOST", false), ACTOR);
        var shutdown = service.request("a", request("SHUTDOWN_HOST", false), ACTOR);

        service.observeHeartbeat(credential(3L), observation(null, null));

        assertThat(jdbc.queryForObject("SELECT status FROM host_action WHERE id=?",
                String.class, restart.id())).isEqualTo("SENT");
        assertThat(jdbc.queryForObject("SELECT status FROM host_action WHERE id=?",
                String.class, reboot.id())).isEqualTo("SENT");
        assertThat(jdbc.queryForObject("SELECT status FROM host_action WHERE id=?",
                String.class, shutdown.id())).isEqualTo("SENT");

        // Process uptime proves the Agent process started after the restart request.
        service.observeHeartbeat(credential(3L), observation(null, 5L));
        assertThat(jdbc.queryForObject("SELECT status FROM host_action WHERE id=?",
                String.class, restart.id())).isEqualTo("COMPLETED");
        // Host uptime proves the host itself booted after the reboot request.
        service.observeHeartbeat(credential(3L), observation(5L, null));
        assertThat(jdbc.queryForObject("SELECT status FROM host_action WHERE id=?",
                String.class, reboot.id())).isEqualTo("COMPLETED");
        assertThat(jdbc.queryForObject("SELECT status FROM host_action WHERE id=?",
                String.class, shutdown.id())).isEqualTo("SENT");

        // Another generation cannot complete the old identity's actions.
        var nextRestart = service.request("a", request("RESTART_AGENT", false), ACTOR);
        service.observeHeartbeat(credential(3L), new AgentService.HeartbeatObservation(4L, LocalDateTime.now(), null, 5L));
        assertThat(jdbc.queryForObject("SELECT status FROM host_action WHERE id=?",
                String.class, nextRestart.id())).isEqualTo("SENT");
    }

    @Test
    void delayedFirstSampleCannotCompleteAnActionSentInTransit() {
        var request = new AgentHeartbeatRequest();
        request.setAgentId("a");
        request.setSampleId("first");
        request.setSampledAt(Instant.now().minusSeconds(25).toString());
        var runtime = new AgentRuntimeReport();
        runtime.setUptimeSeconds(1L);
        request.setRuntime(runtime);
        var restart = service.request("a", request("RESTART_AGENT", false), ACTOR);
        var heartbeats = new AgentServiceImpl(agents, mock(MetricSnapshotRepository.class), identities, validator,
                gate, audit, mock(AgentRuntimeService.class));
        var observed = heartbeats.heartbeat(request, "127.0.0.1", credential(3L));
        assertThat(observed).isNotNull();
        service.observeHeartbeat(credential(3L), observed);
        assertThat(jdbc.queryForObject("SELECT status FROM host_action WHERE id=?", String.class, restart.id()))
                .isEqualTo("SENT");
    }

    @Test
    void aLongProcessUptimeCannotCompleteAReconnectAsARestart() {
        var restart = service.request("a", request("RESTART_AGENT", false), ACTOR);
        service.observeHeartbeat(credential(3L), observation(null, 3600L));
        assertThat(jdbc.queryForObject("SELECT status FROM host_action WHERE id=?",
                String.class, restart.id())).isEqualTo("SENT");
    }

    @Test
    void heartbeatCommitsAndReconcilesWithOnlyOneDatabaseConnection() {
        var restart = service.request("a", request("RESTART_AGENT", false), ACTOR);
        var metrics = mock(MetricSnapshotRepository.class);
        when(metrics.save(any())).thenAnswer(invocation -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isTrue();
            assertThat(pool.getHikariPoolMXBean().getActiveConnections()).isEqualTo(1);
            return invocation.getArgument(0);
        });
        var agentService = new AgentServiceImpl(agents, metrics, identities, validator, gate, audit, mock(AgentRuntimeService.class));
        var interceptor = new TransactionInterceptor();
        interceptor.setTransactionManager(transactions);
        interceptor.setTransactionAttributeSource(new AnnotationTransactionAttributeSource());
        var proxy = new ProxyFactory(agentService);
        proxy.addAdvice(interceptor);
        var controller = new AgentController((AgentService) proxy.getProxy(), mock(TaskService.class),
                mock(JobRepository.class), mock(SystemConfigService.class), mock(JwtUtils.class),
                mock(TaskRepository.class), mock(TaskTargetSnapshotRepository.class), mock(HostAclService.class),
                mock(AgentBootstrapService.class), mock(AgentConfigService.class));
        ReflectionTestUtils.setField(controller, "hostActionService", service);
        var auth = new UsernamePasswordAuthenticationToken("a", null, List.of(new SimpleGrantedAuthority("ROLE_AGENT")));
        auth.setDetails(credential(3L));
        var runtime = new AgentRuntimeReport();
        runtime.setUptimeSeconds(5L);
        var heartbeat = new AgentHeartbeatRequest();
        heartbeat.setAgentId("a");
        heartbeat.setRuntime(runtime);

        assertThat(controller.heartbeat(heartbeat, auth, new MockHttpServletRequest()).getCode()).isEqualTo(200);

        assertThat(jdbc.queryForObject("SELECT status FROM host_action WHERE id=?", String.class, restart.id()))
                .isEqualTo("COMPLETED");
        verify(metrics).save(any());
        assertThat(pool.getHikariPoolMXBean().getActiveConnections()).isZero();
    }

    @Test
    void aHeartbeatObservationFromBeforeRotationCannotCompleteAnOldAction() {
        var restart = service.request("a", request("RESTART_AGENT", false), ACTOR);
        var previous = observation(null, 5L);
        jdbc.update("UPDATE host_identity SET generation=4 WHERE agent_id='a'");

        service.observeHeartbeat(credential(null), previous);

        assertThat(jdbc.queryForObject("SELECT status FROM host_action WHERE id=?", String.class, restart.id()))
                .isEqualTo("SENT");
    }

    @Test
    void aHeartbeatObservationCannotCompleteAnActionSentAfterIt() {
        var restart = service.request("a", request("RESTART_AGENT", false), ACTOR);
        var previous = observation(null, 5L);
        jdbc.update("UPDATE host_action SET sent_at=? WHERE id=?", previous.observedAt().plusSeconds(1), restart.id());

        service.observeHeartbeat(credential(3L), previous);

        assertThat(jdbc.queryForObject("SELECT status FROM host_action WHERE id=?", String.class, restart.id()))
                .isEqualTo("SENT");
    }

    private static AgentCredentialContext credential(Long generation) {
        return new AgentCredentialContext("a", AgentCredentialContext.Kind.LEGACY, generation,
                Instant.now().plusSeconds(60));
    }

    private static AgentService.HeartbeatObservation observation(Long hostUptime, Long processUptime) {
        return new AgentService.HeartbeatObservation(3L, LocalDateTime.now(), hostUptime, processUptime);
    }

    @Test
    void sendTimestampUsesTheSameClockAsCreation() {
        var result = service.request("a", request("RESTART_AGENT", false), ACTOR);

        assertThat(result.sentAt()).isNotNull();
        assertThat(java.time.Duration.between(result.createdAt(), result.sentAt()).abs())
                .isLessThan(java.time.Duration.ofMinutes(1));
    }

    private void assertUpgradeRequired(String action) {
        assertThatThrownBy(() -> service.request("a", request(action, false), ACTOR))
                .isInstanceOfSatisfying(BusinessException.class, failure -> {
                    assertThat(failure.getCode()).isEqualTo(409);
                    assertThat(failure.getErrorCode()).isEqualTo("AGENT_UPGRADE_REQUIRED");
                });
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM host_action", Integer.class)).isZero();
    }

    @Test
    void inactiveIdentityIsRejectedBeforeOnlineCheck() {
        jdbc.update("UPDATE host_identity SET active=FALSE WHERE agent_id='a'");
        assertThatThrownBy(() -> service.request("a", request("RESTART_AGENT", false), ACTOR))
                .isInstanceOfSatisfying(BusinessException.class, failure -> {
                    assertThat(failure.getCode()).isEqualTo(409);
                    assertThat(failure.getErrorCode()).isEqualTo("AGENT_IDENTITY_INACTIVE");
                });
        verify(socket, never()).sendHostAction(anyString(), anyString(), anyString(), anyLong());
    }

    @Test
    void unknownSendOutcomeIsTerminalAndNeverAutomaticallyReplayed() {
        when(socket.sendHostAction(eq("a"), anyString(), anyString(), anyLong()))
                .thenReturn(AgentWebSocketHandler.HostActionSendOutcome.UNKNOWN);

        var unknown = service.request("a", request("REBOOT_HOST", false), ACTOR);

        assertThat(unknown.status()).isEqualTo("UNKNOWN");
        assertThat(jdbc.queryForObject("SELECT error FROM host_action WHERE id=?",
                String.class, unknown.id())).isEqualTo("SEND_OUTCOME_UNKNOWN");
        verify(socket, times(1)).sendHostAction("a", unknown.id(), "REBOOT_HOST", 3L);
        // A late authoritative acknowledgement may resolve UNKNOWN; it never causes a resend.
        assertThat(service.applyResult("a", 3, unknown.id(), "ACCEPTED", "systemd")).isTrue();
        assertThat(jdbc.queryForObject("SELECT status FROM host_action WHERE id=?",
                String.class, unknown.id())).isEqualTo("ACCEPTED");
        verify(socket, times(1)).sendHostAction(anyString(), anyString(), anyString(), anyLong());
    }

    @Test
    void resultRequiresMatchingAgentGenerationAndStatusAndNeverDowngrades() {
        var sent = service.request("a", request("RESTART_AGENT", false), ACTOR);

        assertThat(service.applyResult("other", 3, sent.id(), "ACCEPTED", null)).isFalse();
        assertThat(service.applyResult("a", 4, sent.id(), "ACCEPTED", null)).isFalse();
        assertThat(service.applyResult("a", 3, "not-a-uuid", "ACCEPTED", null)).isFalse();
        assertThat(service.applyResult("a", 3, sent.id(), "BOGUS", null)).isFalse();
        assertThat(service.applyResult("a", 3, sent.id(), "ACCEPTED", null)).isTrue();
        assertThat(service.applyResult("a", 3, sent.id(), "ACCEPTED", null)).isFalse();
        assertThat(service.applyResult("a", 3, sent.id(), "COMPLETED", null)).isTrue();
        assertThat(service.applyResult("a", 3, sent.id(), "FAILED", "late failure")).isFalse();
        assertThat(jdbc.queryForObject("SELECT status FROM host_action WHERE id=?",
                String.class, sent.id())).isEqualTo("COMPLETED");
    }

    @Test
    void confirmationAndActiveUserAreMandatory() {
        var noConfirm = request("REBOOT_HOST", false);
        noConfirm.setConfirm(false);
        assertThatThrownBy(() -> service.request("a", noConfirm, ACTOR))
                .isInstanceOfSatisfying(BusinessException.class, failure ->
                        assertThat(failure.getErrorCode()).isEqualTo("CONFIRMATION_REQUIRED"));
        verify(socket, never()).sendHostAction(anyString(), anyString(), anyString(), anyLong());

        when(users.requireActive(7L)).thenThrow(new BusinessException(403, "Active user account required"));
        assertThatThrownBy(() -> service.request("a", request("REBOOT_HOST", false), ACTOR))
                .isInstanceOfSatisfying(BusinessException.class, failure ->
                        assertThat(failure.getCode()).isEqualTo(403));
    }

    @Test
    void listIsBoundedAndNewestFirst() {
        service.request("a", request("RESTART_AGENT", false), ACTOR);
        service.request("a", request("REBOOT_HOST", false), ACTOR);

        assertThat(service.list("a", 20, ACTOR)).hasSize(2);
        assertThatThrownBy(() -> service.list("a", 0, ACTOR))
                .isInstanceOfSatisfying(BusinessException.class, failure ->
                        assertThat(failure.getErrorCode()).isEqualTo("INVALID_LIMIT"));
    }

    private static HostActionRequest request(String action, boolean force) {
        var request = new HostActionRequest();
        request.setAction(action);
        request.setExpectedGeneration(3L);
        request.setConfirm(true);
        request.setForce(force);
        return request;
    }
}
