package com.easyshell.server.service;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.dto.AgentRuntimeReport;
import com.easyshell.server.model.dto.HostBatchOperation.*;
import com.easyshell.server.model.entity.Agent;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.repository.AgentRepository;
import com.easyshell.server.repository.UserRefreshGenerationRepository;
import com.easyshell.server.repository.UserRepository;
import com.easyshell.server.security.ActiveUser;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.security.UserSessionAccess;
import com.easyshell.server.service.HostBatchService.ApprovalSession;
import com.easyshell.server.service.provision.HostProvisionAttempts;
import com.easyshell.server.support.TemplateH2Database;
import com.easyshell.server.websocket.AgentWebSocketHandler;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class HostBatchServiceTest {
    private static final ActiveUser ACTOR = new ActiveUser(501L, "operator");
    private static final ApprovalSession SESSION = new ApprovalSession(0, "access-grant", Instant.now().plusSeconds(3600));
    private static final String INPUT_RUNTIME = """
            {"protocolVersion":1,"capabilities":["restart_agent"],"serverUrl":"https://old.example"}
            """;

    private JdbcTemplate jdbc;
    private DataSourceTransactionManager manager;
    private HostBatchService service;
    private HostBatchTargets targets;
    private AgentRepository agents;
    private HostIdentityService identities;
    private HostLifecycleService lifecycle;
    private HostProvisionAttempts attempts;
    private ManagedHostLifecycleService managed;
    private UserSessionAccess sessions;
    private AgentConfigService config;
    private HostActionService actions;
    private AgentWebSocketHandler socket;
    private ObjectMapper json;

    @BeforeEach
    void setup() {
        var dataSource = new DriverManagerDataSource(
                TemplateH2Database.newUrl(";MODE=MySQL;DATABASE_TO_LOWER=TRUE"), "sa", "");
        jdbc = new JdbcTemplate(dataSource);
        manager = new DataSourceTransactionManager(dataSource);
        json = new ObjectMapper();
        agents = mock(AgentRepository.class);
        identities = new HostIdentityService(jdbc, agents);
        var acl = mock(HostAclService.class);
        when(acl.activeGeneration(eq(ACTOR.id()), anyString())).thenAnswer(call -> identities.activeGeneration(call.getArgument(1)));
        lifecycle = mock(HostLifecycleService.class);
        attempts = mock(HostProvisionAttempts.class);
        managed = mock(ManagedHostLifecycleService.class);
        var user = new User();
        user.setId(ACTOR.id());
        user.setUsername(ACTOR.username());
        user.setStatus(1);
        var liteUsers = mock(LiteUserAccess.class);
        when(liteUsers.requireActive(ACTOR.id())).thenReturn(user);
        jdbc.update("INSERT INTO sys_user(id,username,status,role,password) VALUES(?,?,1,'viewer','fixture')",
                ACTOR.id(), ACTOR.username());
        jdbc.update("INSERT INTO user_refresh_generation(user_id,generation) VALUES(?,0)", ACTOR.id());
        var users = mock(UserRepository.class);
        when(users.findById(ACTOR.id())).thenReturn(Optional.of(user));
        sessions = new UserSessionAccess(new LiteUserAccess(users), new UserRefreshGenerationRepository(jdbc));
        socket = mock(AgentWebSocketHandler.class);
        when(socket.sendHostAction(anyString(), anyString(), anyString(), anyLong()))
                .thenReturn(AgentWebSocketHandler.HostActionSendOutcome.SENT);
        var audit = mock(AuditLogService.class);
        var urls = mock(AgentServerUrlService.class);
        when(urls.resolve()).thenReturn(Optional.of("https://platform.example"));
        var systemConfig = mock(SystemConfigService.class);
        when(systemConfig.getAgentConfig()).thenReturn(Map.of(AgentConfigService.KEY_HEARTBEAT, "30"));
        config = new AgentConfigService(jdbc, systemConfig, urls, audit, json);
        actions = new HostActionService(jdbc, manager, liteUsers, agents, identities, socket, audit, json,
                mock(AgentCredentialGate.class));
        targets = new HostBatchTargets(jdbc, json, agents, acl, actions, lifecycle, attempts, managed,
                mock(AgentBootstrapService.class), urls, config, socket);
        service = reload();
    }

    @Test
    void recentScopesTheWholePageToTheActorAndReconcilesInThreeReads() {
        var confirmed = Timestamp.from(Instant.now());
        for (int n = 1; n <= 51; n++) {
            var id = batchId(n);
            jdbc.update("""
                    INSERT INTO host_batch_operation(id,actor_id,session_generation,session_token_id,action,
                        values_json,created_at,expires_at,confirmed_at) VALUES(?,?,0,?,'RESTART_AGENT','{}',?,?,?)
                    """, id, n == 51 ? 909L : ACTOR.id(), SESSION.tokenId(), confirmed, confirmed, confirmed);
            jdbc.update("""
                    INSERT INTO host_batch_target(batch_id,position,target_key,agent_id,label,generation,applicability,
                        fingerprint,status,reference_type,reference_id) VALUES
                        (?,1,'agent:b','b','second',3,'EXECUTABLE','fixture','COMPLETED',NULL,NULL),
                        (?,0,'agent:a','a','first',3,'EXECUTABLE','fixture','COMPLETED','HOST_ACTION',?)
                    """, id, id, id);
            jdbc.update("""
                    INSERT INTO host_action(id,agent_id,generation,action,status,requested_by,created_at)
                    VALUES(?,'a',?,'RESTART_AGENT','COMPLETED',?,?)
                    """, id, n == 49 ? 4 : 3, ACTOR.id(), confirmed);
        }
        var counter = new HostBatchReadCount(jdbc);
        for (int size : List.of(1, 10, 50)) {
            var recent = service.recent(ACTOR, SESSION, size);
            assertThat(counter.reads()).as("completed batches: %s", size).isEqualTo(3);
            assertThat(recent).extracting(Receipt::id).containsExactlyElementsOf(
                    IntStream.range(0, size).mapToObj(i -> batchId(50 - i)).toList());
            assertThat(recent).allSatisfy(receipt -> assertThat(receipt.targets())
                    .extracting(ReceiptTarget::label).containsExactly("first", "second"));
        }
        jdbc.update("UPDATE host_batch_target SET status='ACCEPTED' WHERE position=0");
        jdbc.update("UPDATE host_batch_target SET status='PENDING' WHERE position=1 AND batch_id=?", batchId(50));
        jdbc.update("UPDATE host_batch_target SET status='CLAIMED',claimed_at=? WHERE position=1 AND batch_id=?",
                Timestamp.from(Instant.now().minusSeconds(600)), batchId(49));
        var changed = new ApprovalSession(SESSION.generation(), "other", SESSION.expiresAt());
        var results = service.recent(ACTOR, changed, 50);
        assertThat(counter.reads()).isEqualTo(3);
        assertThat(results.get(0).targets()).extracting(ReceiptTarget::status).containsExactly("COMPLETED", "FAILED");
        assertThat(results.get(0).canResumePending()).isFalse();
        assertThat(results.get(0).targets().get(1).reason()).isEqualTo("BATCH_APPROVAL_SESSION_CHANGED");
        assertThat(results.get(1).targets()).extracting(ReceiptTarget::reason)
                .containsExactly("DOMAIN_REFERENCE_UNAVAILABLE", "DISPATCH_OUTCOME_UNKNOWN");
        assertThat(service.recent(ACTOR, SESSION, 1).get(0).canResumePending()).isTrue();
        assertThat(jdbc.queryForObject("SELECT status FROM host_batch_target WHERE batch_id=? AND position=0",
                String.class, batchId(51))).isEqualTo("ACCEPTED");
        verifyNoInteractions(socket);
    }

    @Test
    void provisionReceiptsKeepCredentialAndWaitForUninstallFinalizationEvenAfterUnknown() {
        agent("first", 3, true);
        agent("second", 3, true);
        managedInstall("first", 901);
        managedInstall("second", 902);
        var preview = service.preview(request(Action.UNINSTALL, "second", "first"), ACTOR, SESSION);
        jdbc.update("UPDATE host_batch_operation SET confirmed_at=CURRENT_TIMESTAMP WHERE id=?", preview.id());
        jdbc.update("""
                UPDATE host_batch_target SET status='ACCEPTED',reference_type='PROVISION_ATTEMPT',reference_id=agent_id
                WHERE batch_id=?
                """, preview.id());
        jdbc.update("""
                INSERT INTO host_provision_attempt(id,credential_id,initiated_by,actor_name,status,owner_id,summary,
                    stage_log,created_at,updated_at,deadline_at,finalize_state) VALUES
                ('first',901,501,'operator','FAILED','owner','EXECUTOR_REJECTED','',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,NULL),
                ('second',902,501,'operator','UNINSTALLED','owner','fixture','',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,'FAILED')
                """);
        var receipt = service.recent(ACTOR, SESSION, 50).get(0);
        assertThat(receipt.targets()).extracting(ReceiptTarget::referenceCredentialId).containsExactly(902L, 901L);
        assertThat(receipt.targets()).extracting(ReceiptTarget::reason)
                .containsExactly("UNINSTALL_FINALIZATION_PENDING", "PROVISION_FAILED");
        assertThat(receipt.targets()).extracting(ReceiptTarget::retryable).containsExactly(false, true);
        jdbc.update("UPDATE host_provision_attempt SET finalize_state='DONE' WHERE id='second'");
        assertThat(service.recent(ACTOR, SESSION, 50).get(0).targets()).extracting(ReceiptTarget::status)
                .containsExactly("COMPLETED", "FAILED");
        verifyNoInteractions(attempts);
    }

    @Test
    void previewReadsStayBoundedAcrossActionsAndPreserveInputOrder() {
        var all = IntStream.range(0, 100).mapToObj(i -> new Target("host-" + (100 - i), null)).toList();
        for (var target : all) agent(target.agentId(), 3, true);
        var counter = new HostBatchReadCount(jdbc);
        for (var action : Action.values()) {
            Map<String, Object> values = switch (action) {
                case MIGRATE_CONNECTION -> Map.of("targetUrl", "https://new.example");
                case UPDATE_CONFIG -> Map.of("logLevel", "warn");
                default -> Map.of();
            };
            long small = 0;
            for (int size : List.of(1, 100)) {
                var scope = all.subList(0, size);
                var preview = service.preview(new Request(action, scope, values), ACTOR, SESSION);
                var reads = counter.reads();
                if (size == 1) small = reads;
                assertThat(reads).as("%s with %s hosts", action, size).isEqualTo(small).isBetween(3L, 8L);
                assertThat(preview.targets()).extracting(PreviewTarget::agentId)
                        .containsExactlyElementsOf(scope.stream().map(Target::agentId).toList());
                assertThat(preview.targets()).extracting(PreviewTarget::applicability).containsOnly(switch (action) {
                    case ARCHIVE -> Applicability.BLOCKED;
                    case MIGRATE_CONNECTION, UNINSTALL, REINSTALL -> Applicability.MANUAL;
                    default -> Applicability.EXECUTABLE;
                });
            }
        }
        verifyNoInteractions(agents, attempts, managed, lifecycle);
    }

    @Test
    void archivePreviewUsesOneCredentialProjectionForTheWholeRequest() {
        var all = IntStream.rangeClosed(1, 100).mapToObj(i -> new Target(null, (long) i)).toList();
        jdbc.update("""
                INSERT INTO host_credential(id,ip,ssh_port,ssh_username,auth_type,provision_status)
                SELECT n,CONCAT('192.0.2.',n),22,'fixture','password','SAVED' FROM SYSTEM_RANGE(1,100) AS ids(n)
                """);
        var counter = new HostBatchReadCount(jdbc);
        long small = 0;
        for (int size : List.of(1, 100)) {
            var preview = service.preview(new Request(Action.ARCHIVE, all.subList(0, size), Map.of()), ACTOR, SESSION);
            long reads = counter.reads();
            if (size == 1) small = reads;
            assertThat(reads).isEqualTo(small).isBetween(1L, 5L);
            assertThat(preview.targets()).hasSize(size).extracting(PreviewTarget::applicability)
                    .containsOnly(Applicability.EXECUTABLE);
        }
    }

    @Test
    void removalIncludesHistoricalAndBootstrapOnlyCredentialsWithFreshReservationEvidence() {
        agent("first", 3, true);
        agent("second", 3, true);
        managedInstall("first", 901);
        managedInstall("first", 902);
        jdbc.update("UPDATE host_managed_install SET lifecycle='UNINSTALLED_RESIDUALS'");
        jdbc.update("UPDATE host_credential SET active_attempt_id='busy' WHERE id=902");
        var bootstrap = migrationSession("second", "https://new.example");
        jdbc.update("UPDATE agent_bootstrap_session SET status='COMPLETED' WHERE id=?", bootstrap.id());
        jdbc.update("""
                INSERT INTO host_credential(id,ip,ssh_port,ssh_username,auth_type,provision_status,bootstrap_session_id,lifecycle_session_id)
                VALUES(903,'192.0.2.12',22,'fixture','password','SAVED',?,'pending')
                """, bootstrap.id());
        var counter = new HostBatchReadCount(jdbc);
        var preview = service.preview(request(Action.REMOVE_RECORD, "first", "second"), ACTOR, SESSION);
        assertThat(counter.reads()).isEqualTo(7);
        assertThat(preview.targets()).extracting(PreviewTarget::reason)
                .containsExactly("PROVISION_ALREADY_ACTIVE", "LIFECYCLE_SESSION_ACTIVE");
        jdbc.update("UPDATE host_credential SET target_revision=target_revision+1 WHERE id=901");
        assertThatThrownBy(() -> service.confirm(preview.id(), ACTOR, SESSION))
                .isInstanceOfSatisfying(BusinessException.class,
                        error -> assertThat(error.getErrorCode()).isEqualTo("BATCH_PREVIEW_STALE"));
        verify(lifecycle, never()).removeBatchHost(anyString(), anyLong(), anyString(), any());
    }

    @Test
    void restartUsesOnlyLatestActionForExactGenerationAndCannotRevealUnavailableHosts() {
        agent("current", 3, true);
        agent("stale", 3, true);
        agent("inactive", 5, true);
        jdbc.update("UPDATE host_identity SET active=0 WHERE agent_id='inactive'");
        jdbc.update("""
                INSERT INTO host_action(id,agent_id,generation,action,status,requested_by,created_at) VALUES
                ('a','current',3,'RESTART_AGENT','COMPLETED',501,CURRENT_TIMESTAMP),
                ('b','current',3,'RESTART_AGENT','UNKNOWN',501,CURRENT_TIMESTAMP),
                ('c','stale',2,'RESTART_AGENT','UNKNOWN',501,CURRENT_TIMESTAMP)
                """);
        var request = request(Action.RESTART_AGENT, "stale", "CURRENT", "inactive", "absent", "current-2");
        var preview = service.preview(request, ACTOR, SESSION);
        assertThat(preview.targets()).extracting(PreviewTarget::reason)
                .containsExactly(null, "TARGET_NOT_FOUND", "TARGET_NOT_FOUND", "TARGET_NOT_FOUND", "TARGET_NOT_FOUND");
        var scope = request(Action.RESTART_AGENT, "current", "stale");
        var states = targets.preview(scope.action(), scope.targets(), Map.of(), ACTOR.id(), null);
        assertThat(states.get(0).reason()).isEqualTo("RESTART_OUTCOME_UNKNOWN");
        for (int i = 0; i < scope.targets().size(); i++) {
            assertThat(states.get(i)).isEqualTo(targets.assess(scope.action(), scope.targets().get(i), Map.of(), ACTOR.id()));
        }
        assertThat(targets.preview(scope.action(), scope.targets(), Map.of(), 909L, null))
                .extracting(HostBatchTargets.Assessment::reason).containsOnly("TARGET_NOT_FOUND");
    }

    @Test
    void configOverridesMatchSingleReadsAndReceiptsFenceReplacedHostsAndHashes() {
        agent("a", 3, true);
        agent("b", 4, true);
        agent("c", 5, false);
        jdbc.update("""
                INSERT INTO agent_config_override(agent_id,config_json,updated_by,updated_at) VALUES
                ('a','{"heartbeatInterval":" 45 ","logLevel":" DEBUG "}',501,CURRENT_TIMESTAMP),
                ('b','{"heartbeatInterval":5000,"logLevel":"unsupported"}',501,CURRENT_TIMESTAMP),
                ('c','bad data',501,CURRENT_TIMESTAMP)
                """);
        var scope = request(Action.UPDATE_CONFIG, "a", "b", "c").targets();
        var assessments = targets.preview(Action.UPDATE_CONFIG, scope, Map.of(), ACTOR.id(), null);
        for (int i = 0; i < scope.size(); i++) {
            assertThat(assessments.get(i)).isEqualTo(targets.assess(Action.UPDATE_CONFIG, scope.get(i), Map.of(), ACTOR.id()));
        }
        var preview = service.preview(new Request(Action.UPDATE_CONFIG, scope, Map.of("logLevel", "warn")), ACTOR, SESSION);
        service.confirm(preview.id(), ACTOR, SESSION);
        jdbc.update("UPDATE host_identity SET generation=6 WHERE agent_id='a'");
        jdbc.update("DELETE FROM agent_config_override WHERE agent_id='b'");
        var counter = new HostBatchReadCount(jdbc);
        var recent = service.recent(ACTOR, SESSION, 50);
        assertThat(counter.reads()).isEqualTo(3);
        assertThat(recent.get(0).targets()).extracting(ReceiptTarget::reason)
                .containsExactly("AGENT_GENERATION_CHANGED", "CONFIG_SUPERSEDED", null);
        assertThat(recent.get(0).targets().get(2).status()).isEqualTo("AWAITING_ONLINE");
    }

    private static String batchId(long n) {
        return new UUID(0, n).toString();
    }

    @Test
    void revokedAccountGenerationRejectsApprovalWithoutDispatch() {
        agent("first", 3, true);
        var preview = service.preview(request(Action.RESTART_AGENT, "first"), ACTOR, SESSION);
        jdbc.update("UPDATE user_refresh_generation SET generation=1 WHERE user_id=?", ACTOR.id());
        assertThatThrownBy(() -> service.confirm(preview.id(), ACTOR, SESSION))
                .isInstanceOfSatisfying(BusinessException.class, error -> assertThat(error.getCode()).isEqualTo(401));
        verify(socket, never()).sendHostAction(anyString(), anyString(), anyString(), anyLong());
    }

    @Test
    void staleSecondTargetAndDifferentSessionRejectEntireApprovalBeforeDispatch() {
        agent("first", 3, true);
        agent("other", 4, true);
        var preview = service.preview(request(Action.RESTART_AGENT, "first", "other"), ACTOR, SESSION);
        assertThatThrownBy(() -> service.confirm(preview.id(), ACTOR,
                        new ApprovalSession(0, "different-grant", SESSION.expiresAt())))
                .isInstanceOfSatisfying(BusinessException.class,
                        error -> assertThat(error.getErrorCode()).isEqualTo("BATCH_NOT_FOUND"));
        assertThatThrownBy(() -> service.confirm(preview.id(), ACTOR,
                        new ApprovalSession(SESSION.generation(), SESSION.tokenId(), Instant.now().minusSeconds(1))))
                .isInstanceOfSatisfying(BusinessException.class,
                        error -> assertThat(error.getErrorCode()).isEqualTo("BATCH_APPROVAL_SESSION_EXPIRED"));

        jdbc.update("UPDATE host_identity SET generation=5 WHERE agent_id='other'");
        assertThatThrownBy(() -> service.confirm(preview.id(), ACTOR, SESSION))
                .isInstanceOfSatisfying(BusinessException.class,
                        error -> assertThat(error.getErrorCode()).isEqualTo("BATCH_PREVIEW_STALE"));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM host_action", Long.class)).isZero();
        verify(socket, never()).sendHostAction(anyString(), anyString(), anyString(), anyLong());
    }

    @Test
    void parallelConfirmAndReloadKeepOneRestartReference() throws Exception {
        agent("first", 3, true);
        var preview = service.preview(request(Action.RESTART_AGENT, "first"), ACTOR, SESSION);
        var pool = Executors.newFixedThreadPool(2);
        try {
            Callable<Receipt> confirm = () -> service.confirm(preview.id(), ACTOR, SESSION);
            for (var result : pool.invokeAll(List.of(confirm, confirm))) assertThat(result.get().id()).isEqualTo(preview.id());
        } finally {
            pool.shutdownNow();
        }

        var receipt = reload().receipt(preview.id(), ACTOR, SESSION);
        var row = receipt.targets().get(0);
        assertThat(row.referenceType()).isEqualTo("HOST_ACTION");
        assertThat(row.status()).isEqualTo("ACCEPTED");
        assertThat(row.ip()).isEqualTo("192.0.2.10");
        verify(socket, times(1)).sendHostAction("first", row.referenceId(), HostActionService.RESTART_AGENT, 3);
    }

    @Test
    void competingReplacementPreviewsNeverDispatchOrReviveTheWithdrawnTarget() throws Exception {
        agent("pending", 3, true);
        var original = service.preview(request(Action.RESTART_AGENT, "pending"), ACTOR, SESSION);
        jdbc.update("UPDATE host_batch_operation SET confirmed_at=CURRENT_TIMESTAMP WHERE id=?", original.id());
        jdbc.update("UPDATE host_batch_target SET status='PENDING' WHERE batch_id=?", original.id());
        var replacement = new ApprovalSession(SESSION.generation(), "new", SESSION.expiresAt());
        var pool = Executors.newFixedThreadPool(2);
        try {
            Callable<String> retry = () -> {
                try {
                    return service.retry(original.id(), ACTOR, replacement).targets().get(0).agentId();
                } catch (BusinessException rejected) {
                    return rejected.getErrorCode();
                }
            };
            var futures = pool.invokeAll(List.of(retry, retry));
            // Once withdrawn, a retryable failure may be independently previewed again.
            assertThat(List.of(futures.get(0).get(), futures.get(1).get()))
                    .contains("pending").isSubsetOf("pending", "BATCH_NO_SAFE_RETRY");
        } finally {
            pool.shutdownNow();
        }
        var withdrawn = service.recent(ACTOR, SESSION, 50).get(0).targets().get(0);
        assertThat(withdrawn.status()).isEqualTo("FAILED");
        assertThat(withdrawn.reason()).isEqualTo("BATCH_APPROVAL_SESSION_CHANGED");
        assertThat(withdrawn.referenceId()).isNull();
        verify(socket, never()).sendHostAction(anyString(), anyString(), anyString(), anyLong());
    }

    @Test
    void interruptedDispatchUnderANewGrantRequiresFreshApprovalForOnlyNeverClaimedTargets() {
        agent("pending", 3, true);
        agent("claimed", 4, true);
        agent("unknown", 5, true);
        var original = service.preview(request(Action.RESTART_AGENT, "pending", "claimed", "unknown"), ACTOR, SESSION);
        jdbc.update("UPDATE host_batch_operation SET confirmed_at=CURRENT_TIMESTAMP WHERE id=?", original.id());
        jdbc.update("UPDATE host_batch_target SET status='PENDING' WHERE batch_id=? AND position=0", original.id());
        jdbc.update("UPDATE host_batch_target SET status='CLAIMED',claimed_at=CURRENT_TIMESTAMP WHERE batch_id=? AND position=1",
                original.id());
        jdbc.update("UPDATE host_batch_target SET status='UNKNOWN' WHERE batch_id=? AND position=2", original.id());
        assertThat(service.receipt(original.id(), ACTOR, SESSION).canResumePending()).isTrue();

        jdbc.update("UPDATE user_refresh_generation SET generation=1 WHERE user_id=?", ACTOR.id());
        var current = new ApprovalSession(1, "new-grant", Instant.now().plusSeconds(3600));
        var receipt = reload().receipt(original.id(), ACTOR, current);
        assertThat(receipt.canResumePending()).isFalse();
        assertThat(receipt.targets()).extracting(ReceiptTarget::status).containsExactly("FAILED", "PENDING", "UNKNOWN");
        assertThat(receipt.targets()).extracting(ReceiptTarget::retryable).containsExactly(true, false, false);
        assertThat(receipt.targets().get(0).reason()).isEqualTo("BATCH_APPROVAL_SESSION_CHANGED");
        assertThatThrownBy(() -> service.confirm(original.id(), ACTOR, current)).isInstanceOf(BusinessException.class);

        var retry = service.retry(original.id(), ACTOR, current);
        assertThat(retry.id()).isNotEqualTo(original.id());
        assertThat(retry.targets()).extracting(PreviewTarget::agentId).containsExactly("pending");
        assertThat(jdbc.queryForObject("SELECT status FROM host_batch_target WHERE batch_id=? AND position=0",
                String.class, original.id())).isEqualTo("FAILED");
        verify(socket, never()).sendHostAction(anyString(), anyString(), anyString(), anyLong());
        service.confirm(retry.id(), ACTOR, current);
        verify(socket).sendHostAction(eq("pending"), anyString(), eq(HostActionService.RESTART_AGENT), eq(3L));
        verify(socket, times(1)).sendHostAction(anyString(), anyString(), anyString(), anyLong());
    }

    @Test
    void expiredOrUnknownWorkCannotBeReplayedAndKnownUnsentWorkNeedsFreshApproval() {
        agent("unknown", 3, true);
        agent("unsent", 3, true);
        when(socket.sendHostAction(eq("unknown"), anyString(), anyString(), anyLong()))
                .thenReturn(AgentWebSocketHandler.HostActionSendOutcome.UNKNOWN);
        when(socket.sendHostAction(eq("unsent"), anyString(), anyString(), anyLong()))
                .thenReturn(AgentWebSocketHandler.HostActionSendOutcome.NOT_SENT);
        var expired = service.preview(request(Action.RESTART_AGENT, "unknown"), ACTOR, SESSION);
        jdbc.update("UPDATE host_batch_operation SET expires_at=? WHERE id=?",
                Timestamp.from(Instant.now().minusSeconds(1)), expired.id());
        assertThatThrownBy(() -> service.confirm(expired.id(), ACTOR, SESSION))
                .isInstanceOfSatisfying(BusinessException.class,
                        error -> assertThat(error.getErrorCode()).isEqualTo("BATCH_PREVIEW_EXPIRED"));

        var preview = service.preview(request(Action.RESTART_AGENT, "unknown", "unsent"), ACTOR, SESSION);
        var result = service.confirm(preview.id(), ACTOR, SESSION);
        assertThat(result.targets()).extracting(ReceiptTarget::status).containsExactly("UNKNOWN", "FAILED");
        assertThat(result.targets()).extracting(ReceiptTarget::retryable).containsExactly(false, true);
        var fresh = service.retry(preview.id(), ACTOR, SESSION);
        assertThat(fresh.id()).isNotEqualTo(preview.id());
        assertThat(fresh.targets()).extracting(PreviewTarget::agentId).containsExactly("unsent");
        service.confirm(preview.id(), ACTOR, SESSION);
        verify(socket, times(1)).sendHostAction(eq("unknown"), anyString(), anyString(), anyLong());
        verify(socket, times(1)).sendHostAction(eq("unsent"), anyString(), anyString(), anyLong());
    }

    @Test
    void receiptAndRetryPolicyNeverInferAReasonFromExceptionText() {
        assertThat(HostBatchTargets.reason(new BusinessException(503, "PROVISION_OWNER_LOST: detail")))
                .isEqualTo("DOMAIN_REJECTED");
        assertThat(HostBatchTargets.reason(new BusinessException(409, "HOST_GENERATION_CHANGED", "BATCH_PREVIEW_STALE")))
                .isEqualTo("HOST_GENERATION_CHANGED");
    }

    @Test
    void offlineSparseConfigurationNeedsAnAuthenticatedSameGenerationReport() {
        var agent = agent("offline", 3, false);
        var preview = service.preview(new Request(Action.UPDATE_CONFIG, List.of(new Target("offline", null)),
                Map.of("logLevel", "warn")), ACTOR, SESSION);
        assertThat(preview.targets().get(0).currentValues()).containsEntry("heartbeatInterval", 30);
        var target = service.confirm(preview.id(), ACTOR, SESSION).targets().get(0);
        assertThat(target.status()).isEqualTo("AWAITING_ONLINE");
        assertThat(config.hostConfig("offline").desired()).containsEntry("heartbeatInterval", 30).containsEntry("logLevel", "warn");
        assertThat(jdbc.queryForObject("SELECT config_json FROM agent_config_override WHERE agent_id='offline'", String.class))
                .isEqualTo("{\"logLevel\":\"warn\"}");

        var report = new AgentRuntimeReport();
        report.setConfigHash(target.referenceId());
        var runtime = new AgentRuntimeService(json, jdbc);
        runtime.record(agent, report, 3L);
        report.setHeartbeatInterval(60);
        report.setLogLevel("warn");
        runtime.record(agent, report, 3L);
        report.setHeartbeatInterval(30);
        runtime.record(agent, report, 2L);
        assertThat(reload().receipt(preview.id(), ACTOR, SESSION).targets().get(0).status()).isEqualTo("AWAITING_ONLINE");
        runtime.record(agent, report, 3L);
        assertThat(reload().receipt(preview.id(), ACTOR, SESSION).targets().get(0).status()).isEqualTo("COMPLETED");
    }

    @Test
    void managedCanaryHoldsOthersUntilAuthenticatedReconnectAndSeparateExpansion() {
        agent("first", 3, true);
        agent("second", 3, true);
        agent("manual", 3, false);
        managedInstall("first", 901);
        managedInstall("second", 902);
        when(attempts.reinstallCredentialForAgent("manual")).thenReturn(null);
        var calls = new ArrayList<String>();
        when(managed.migrate(any(ReviewedHost.class), anyString(), eq(true), eq(ACTOR.id()), eq(ACTOR.username()), any()))
                .thenAnswer(call -> {
                    ReviewedHost host = call.getArgument(0);
                    assertThat(host.expectedGeneration()).isEqualTo(3L);
                    String agent = host.agentId();
                    String url = call.getArgument(1);
                    Function<Supplier<AgentBootstrapService.Created>, AgentBootstrapService.Created> admit = call.getArgument(5);
                    calls.add(agent);
                    return admit.apply(() -> migrationSession(agent, url));
                });
        var preview = service.preview(new Request(Action.MIGRATE_CONNECTION,
                List.of(new Target("manual", null), new Target("first", null), new Target("second", null)),
                Map.of("targetUrl", "https://new.example")), ACTOR, SESSION);
        assertThat(preview.targets().get(0).applicability()).isEqualTo(Applicability.MANUAL);
        assertThat(preview.targets().get(1).currentUrl()).isEqualTo("https://old.example");
        assertThat(preview.suggestedUrl()).isEqualTo("https://platform.example");
        assertThat(preview.targets().get(1).canary()).isTrue();
        var receipt = service.confirm(preview.id(), ACTOR, SESSION);
        assertThat(receipt.targets()).extracting(ReceiptTarget::status).containsExactly("SKIPPED", "ACCEPTED", "HELD");
        assertThat(calls).containsExactly("first");
        assertThatThrownBy(() -> service.expand(preview.id(), ACTOR, SESSION))
                .isInstanceOfSatisfying(BusinessException.class,
                        error -> assertThat(error.getErrorCode()).isEqualTo("BATCH_CANARY_NOT_VERIFIED"));

        String canary = receipt.targets().get(1).referenceId();
        jdbc.update("UPDATE agent_bootstrap_session SET installer_verified_at=CURRENT_TIMESTAMP(6) WHERE id=?", canary);
        assertThat(reload().receipt(preview.id(), ACTOR, SESSION).canContinue()).isFalse();
        jdbc.update("UPDATE agent_bootstrap_session SET reconnect_verified_at=CURRENT_TIMESTAMP(6),status='COMPLETED' WHERE id=?", canary);
        assertThat(reload().receipt(preview.id(), ACTOR, SESSION).canContinue()).isTrue();
        assertThat(calls).containsExactly("first");
        when(lifecycle.activeJobs("second")).thenReturn(1L);
        assertThatThrownBy(() -> service.expand(preview.id(), ACTOR, SESSION))
                .isInstanceOfSatisfying(BusinessException.class,
                        error -> assertThat(error.getErrorCode()).isEqualTo("BATCH_PREVIEW_STALE"));
        assertThat(calls).containsExactly("first");
        when(lifecycle.activeJobs("second")).thenReturn(0L);
        service.expand(preview.id(), ACTOR, SESSION);
        service.expand(preview.id(), ACTOR, SESSION);
        assertThat(calls).containsExactly("first", "second");
    }

    @Test
    void archivedAndRegisteredCredentialTargetsDoNotBecomeRemovals() {
        agent("registered", 3, false);
        jdbc.update("INSERT INTO host_credential(id,agent_id,ip,host_name,ssh_port,ssh_username,auth_type,provision_status) "
                + "VALUES(910,'registered','192.0.2.10','duplicate',22,'fixture','password','SAVED')");
        jdbc.update("INSERT INTO host_credential(id,ip,host_name,ssh_port,ssh_username,auth_type,provision_status,archived_at) "
                + "VALUES(911,'192.0.2.11','duplicate',22,'fixture','password','SAVED',CURRENT_TIMESTAMP)");
        var preview = service.preview(new Request(Action.ARCHIVE, List.of(new Target(null, 910L), new Target(null, 911L),
                new Target("registered", null)), null), ACTOR, SESSION);
        assertThat(preview.targets()).extracting(PreviewTarget::reason)
                .containsExactly("REGISTERED_AGENT_REQUIRED", "TARGET_ARCHIVED", "TARGET_TYPE_MISMATCH");
        assertThat(service.confirm(preview.id(), ACTOR, SESSION).targets()).extracting(ReceiptTarget::status)
                .containsOnly("SKIPPED");
        verifyNoInteractions(attempts);
    }

    private HostBatchService reload() {
        return new HostBatchService(jdbc, json, sessions, targets, identities, lifecycle, managed, config, actions, attempts, manager);
    }

    private Agent agent(String id, long generation, boolean connected) {
        jdbc.update("""
                INSERT INTO agent(id,hostname,ip,status,registered_at,runtime_generation,runtime_updated_at,runtime_json)
                VALUES(?,?,?,?,CURRENT_TIMESTAMP,?,CURRENT_TIMESTAMP,?)
                """, id, "duplicate", "192.0.2.10", connected ? 1 : 0, generation, INPUT_RUNTIME);
        jdbc.update("INSERT INTO host_identity(agent_id,generation,active) VALUES(?,?,1)", id, generation);
        var agent = new Agent();
        agent.setId(id);
        agent.setHostname("duplicate");
        agent.setIp("192.0.2.10");
        agent.setRegisteredAt(LocalDateTime.now());
        agent.setRuntimeGeneration(generation);
        agent.setRuntimeUpdatedAt(LocalDateTime.now());
        agent.setRuntimeJson(INPUT_RUNTIME);
        when(agents.findById(id)).thenReturn(Optional.of(agent));
        when(socket.isAgentConnected(id)).thenReturn(connected);
        return agent;
    }

    private void managedInstall(String id, long credential) {
        jdbc.update("INSERT INTO host_credential(id,ip,ssh_port,ssh_username,auth_type,provision_status,ssh_password_encrypted) "
                + "VALUES(?,'192.0.2.10',22,'fixture','password','INSTALLED','fixture')", credential);
        jdbc.update("""
                INSERT INTO host_managed_install(id,credential_id,attempt_id,install_nonce,target_revision,agent_id,
                    arch,host_key_sha256,binary_sha256,config_sha256,unit_sha256,unit_path,inventory_json,lifecycle,created_at,updated_at)
                VALUES(?,?,?,'nonce',1,?,'amd64','pin','binary','config','unit','fixture','{}','INSTALLED',
                    CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)
                """, UUID.randomUUID().toString(), credential, UUID.randomUUID().toString(), id);
        when(attempts.reinstallCredentialForAgent(id)).thenReturn(credential);
        when(managed.canMigrateAutomatically(id)).thenReturn(true);
    }

    private AgentBootstrapService.Created migrationSession(String agent, String url) {
        String id = UUID.randomUUID().toString();
        jdbc.update("""
                INSERT INTO agent_bootstrap_session(id,token_hash,agent_id,mode,operation,from_mode,
                    generation,server_url,status,initiated_by,expires_at,created_at)
                VALUES(?,?,?,'legacy','MIGRATE_URL','legacy',3,?,'WAITING',?, ?, CURRENT_TIMESTAMP)
                """, id, AgentBootstrapService.hash(id), agent, url, ACTOR.id(), Timestamp.from(Instant.now().plusSeconds(300)));
        return new AgentBootstrapService.Created(id, "never-in-receipt", agent, "legacy", "MIGRATE_URL", "legacy",
                3L, url, agent, "never-in-receipt", List.of());
    }

    private static Request request(Action action, String... agentIds) {
        return new Request(action, java.util.Arrays.stream(agentIds).map(id -> new Target(id, null)).toList(), null);
    }
}
