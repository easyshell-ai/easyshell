package com.easyshell.server.hostsecurity;

import com.easyshell.server.ai.context.SessionMutationLease;
import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.ai.service.ModelOutboundPolicy;
import com.easyshell.server.ai.service.ProviderConnectionRepository;
import com.easyshell.server.ai.service.ProviderConnectionService;
import com.easyshell.server.ai.service.ProviderModelDiscoveryService;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.hostsecurity.entity.HostSecurityScan;
import com.easyshell.server.hostsecurity.entity.HostSecurityScanTarget;
import com.easyshell.server.hostsecurity.model.HostSecurityScanStatus;
import com.easyshell.server.hostsecurity.model.HostSecurityScanTargetState;
import com.easyshell.server.hostsecurity.model.HostSecurityScanType;
import com.easyshell.server.hostsecurity.model.dto.HostSecurityScanCreateRequest;
import com.easyshell.server.hostsecurity.model.dto.HostSecurityScanCreateRequest.AutoApprove;
import com.easyshell.server.hostsecurity.repository.HostSecurityScanRepository;
import com.easyshell.server.hostsecurity.repository.HostSecurityScanTargetRepository;
import com.easyshell.server.hostsecurity.service.HostSecurityScanAdmissionWriter;
import com.easyshell.server.hostsecurity.service.HostSecurityScanAdmissionWriter.Confirmation;
import com.easyshell.server.hostsecurity.service.HostSecurityScanService;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.repository.SystemConfigRepository;
import com.easyshell.server.security.ActiveUser;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.service.AgentConnectionProbe;
import com.easyshell.server.service.AuditLogService;
import com.easyshell.server.service.HostIdentityService;
import com.easyshell.server.support.TemplateH2Database;
import com.easyshell.server.util.CryptoUtils;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@DisplayName("H-1 scan service — idempotent admission and frozen generations")
class HostSecurityScanServiceTest {

    private final HostSecurityScanRepository scans = mock(HostSecurityScanRepository.class);
    private final HostSecurityScanTargetRepository targets = mock(HostSecurityScanTargetRepository.class);
    private final HostIdentityService identities = mock(HostIdentityService.class);
    private final HostSecurityScanAdmissionWriter writer = mock(HostSecurityScanAdmissionWriter.class);
    private final LiteUserAccess users = mock(LiteUserAccess.class);
    private final AuditLogService audit = mock(AuditLogService.class);
    private final AiChatSessionRepository sessions = mock(AiChatSessionRepository.class);
    private final AgentConnectionProbe agentConnections = mock(AgentConnectionProbe.class);
    private final ProviderConnectionService providers = mock(ProviderConnectionService.class);
    private final HostSecurityScanService service = new HostSecurityScanService(
            scans, targets, identities, writer, new ObjectMapper(), users, audit, sessions);

    private final ActiveUser actor = new ActiveUser(7L, "alice");
    private static final String KEY = "scan-submission-key-0001";

    @BeforeEach
    void setup() {
        User user = new User();
        user.setId(7L);
        user.setUsername("alice");
        user.setStatus(1);
        when(users.requireActive(7L)).thenReturn(user);
        service.setProviders(providers);
        service.setAgentConnections(agentConnections);
        when(agentConnections.isConnected(anyString())).thenReturn(true);
        when(sessions.findById("session-1")).thenReturn(Optional.of(session("session-1", 7L)));
        when(identities.activeGenerations(List.of("host-1"))).thenReturn(Map.of("host-1", 3L));
        when(writer.admit(any(HostSecurityScan.class), anyMap(), any(), eq("alice"), any()))
                .thenAnswer(invocation -> {
                    HostSecurityScan scan = invocation.getArgument(0);
                    scan.setId(42L);
                    return scan;
                });
        when(targets.findByScanId(42L)).thenReturn(List.of(new HostSecurityScanTarget(42L, "host-1", 3)));
    }

    @Test
    @DisplayName("admission freezes each target generation and stores session/actor snapshots")
    void admissionFreezesTargets() {
        when(identities.activeGenerations(List.of("host-1", "host-2"))).thenReturn(Map.of("host-1", 3L, "host-2", 4L));
        HostSecurityScan scan = service.create(request("host-1", "host-2"), KEY, actor, "127.0.0.1");

        assertThat(scan.getId()).isEqualTo(42L);
        assertThat(scan.getScanType()).isEqualTo(HostSecurityScanType.MANUAL);
        assertThat(scan.getStatus()).isEqualTo(HostSecurityScanStatus.PENDING);
        assertThat(scan.getActorUserId()).isEqualTo(7L);
        assertThat(scan.getAiSessionId()).isEqualTo("session-1");
        assertThat(scan.getActiveSessionId()).isEqualTo("session-1");
        assertThat(scan.getSubmissionKeyDigest()).hasSize(64);
        assertThat(scan.getRequestDigest()).hasSize(64);
        assertThat(scan.getRequestSnapshotJson()).contains("host-1", "host-2", "\"objective\"");
        assertThat(scan.getDefinitionSnapshotJson()).contains("\"generation\":3");

        verify(identities).activeGenerations(List.of("host-1", "host-2"));
        verifyNoMoreInteractions(identities);
        verify(writer).admit(scan, Map.of("host-1", 3L, "host-2", 4L),
                new Confirmation(KEY, null, null, null, null, null), "alice", "127.0.0.1");
    }

    @Test
    @DisplayName("actor can bind a scan to their own session")
    void ownSessionAccepted() {
        HostSecurityScan scan = service.create(request("host-1"), KEY, actor, null);

        assertThat(scan.getId()).isEqualTo(42L);
        verify(writer).admit(any(HostSecurityScan.class), anyMap(), any(), eq("alice"), any());
    }

    @Test
    void onlyAnExplicitFreshSessionRequestMayOmitTheTranscriptIdOrSupplyATitle() throws Exception {
        var json = new ObjectMapper();
        String body = """
                {"objective":"review","targetAgentIds":["host-1"]%s}
                """;
        for (String fields : List.of("", ",\"createSession\":false", ",\"sessionTitle\":\"new\"",
                ",\"aiSessionId\":\"session-1\",\"createSession\":true",
                ",\"aiSessionId\":\"session-1\",\"sessionTitle\":\"overwrite\"",
                ",\"aiSessionId\":\"\",\"createSession\":true", ",\"createSession\":true,\"sessionTitle\":\" \"",
                ",\"createSession\":true,\"sessionTitle\":\"" + "x".repeat(129) + "\"")) {
            var input = json.readValue(body.formatted(fields), HostSecurityScanCreateRequest.class);
            assertThatThrownBy(() -> service.create(input, KEY, actor, null))
                    .isInstanceOfSatisfying(BusinessException.class, failure -> assertThat(failure.getCode()).isEqualTo(400));
        }
        for (String fields : List.of(",\"createSession\":\"true\"", ",\"createSession\":1",
                ",\"createSession\":true,\"sessionTitle\":123")) {
            assertThatThrownBy(() -> json.readValue(body.formatted(fields), HostSecurityScanCreateRequest.class))
                    .isInstanceOf(JsonProcessingException.class);
        }
        verifyNoInteractions(sessions, scans, writer, identities);

        var input = json.readValue(body.formatted(",\"createSession\":true,\"sessionTitle\":\"Review\""),
                HostSecurityScanCreateRequest.class);
        var scan = service.create(input, KEY, actor, null);
        verify(writer).admit(scan, Map.of("host-1", 3L), new Confirmation(KEY, null, null, null, "Review", null), "alice", null);
        verifyNoInteractions(sessions);
        verify(scans, never()).findByActiveSessionId(any());
        assertThat(scan.getRequestSnapshotJson()).doesNotContain("createSession", "Review");
    }

    @Test
    @DisplayName("another account's session is rejected before any scan, target or audit write")
    void foreignSessionRejectedWithoutSideEffects() {
        when(sessions.findById("session-1")).thenReturn(Optional.of(session("session-1", 8L)));
        HostSecurityScan otherScan = scan(77L, HostSecurityScanStatus.RUNNING);
        otherScan.setActiveSessionId("session-1");
        when(scans.findByActiveSessionId("session-1")).thenReturn(Optional.of(otherScan));

        assertThatThrownBy(() -> service.create(request("host-1"), KEY, actor, "127.0.0.1"))
                .isInstanceOf(BusinessException.class)
                .extracting(failure -> ((BusinessException) failure).getCode())
                .isEqualTo(404);

        assertThat(otherScan.getStatus()).isEqualTo(HostSecurityScanStatus.RUNNING);
        assertThat(otherScan.getActiveSessionId()).isEqualTo("session-1");
        verifyNoInteractions(writer, audit);
        verify(scans, never()).findByActiveSessionId(anyString());
        verify(scans, never()).saveAndFlush(any());
    }

    @Test
    @DisplayName("a missing session is rejected before any scan, target or audit write")
    void missingSessionRejectedWithoutSideEffects() {
        when(sessions.findById("session-1")).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.create(request("host-1"), KEY, actor, "127.0.0.1"))
                .isInstanceOf(BusinessException.class)
                .extracting(failure -> ((BusinessException) failure).getCode())
                .isEqualTo(404);

        verifyNoInteractions(writer, audit);
        verify(scans, never()).saveAndFlush(any());
    }

    @Test
    @DisplayName("same Idempotency-Key and request returns the same scan without a second insert")
    void sameKeyAndRequestReplays() {
        HostSecurityScan first = service.create(request("host-1"), KEY, actor, null);
        // Original H-1 digest: no implicit policy, scope, or draft fields may invalidate a lost response.
        assertThat(first.getRequestDigest()).isEqualTo("8e31ca6a7446868016501fa929286d98070442afb8fba02ebae11f03d578fad6");
        when(scans.findByActorUserIdAndSubmissionKeyDigest(eq(7L), anyString()))
                .thenReturn(Optional.of(first));

        HostSecurityScan second = service.create(request("host-1"), KEY, actor, null);

        assertThat(second.getId()).isEqualTo(first.getId());
        verify(writer).admit(any(), anyMap(), any(), anyString(), any());
    }

    @Test
    void draftHeadersMustBePairedAndBoundToTheOriginalKeyEvenBeforeLookup() {
        var input = request("host-1");
        for (Runnable attempt : List.<Runnable>of(
                () -> service.create(input, KEY, actor, null, KEY, null),
                () -> service.create(input, KEY, actor, null, null, 1L),
                () -> service.create(input, KEY, actor, null, "another-draft-key", 1L),
                () -> service.create(input, KEY, actor, null, KEY, 0L))) {
            assertThatThrownBy(attempt::run).isInstanceOfSatisfying(BusinessException.class,
                    error -> assertThat(error.getCode()).isEqualTo(400));
        }
        verifyNoInteractions(scans, writer, identities, audit);
    }

    @Test
    void approvalAndDraftAreBoundToTheReceiptButNeverInSharedSnapshots() {
        var input = request("host-1");
        input.setAutoApprove(new AutoApprove("BACKEND", List.of("MEDIUM", "LOW")));
        var first = service.create(input, KEY, actor, null, KEY, 4L);
        when(scans.findByActorUserIdAndSubmissionKeyDigest(7L, first.getSubmissionKeyDigest()))
                .thenReturn(Optional.of(first));
        assertThat(first.getRequestSnapshotJson() + first.getDefinitionSnapshotJson())
                .doesNotContain("autoApprove", "BACKEND", "MEDIUM", KEY, "draftVersion");
        input.setAutoApprove(new AutoApprove("BACKEND", List.of("LOW", "MEDIUM", "LOW")));
        assertThat(service.create(input, KEY, actor, null, KEY, 4L)).isSameAs(first);
        assertThat(service.submitted(KEY, actor)).isSameAs(first);
        for (Runnable attempt : List.<Runnable>of(
                () -> service.create(input, KEY, actor, null),
                () -> service.create(input, KEY, actor, null, KEY, 5L),
                () -> {
                    input.setAutoApprove(new AutoApprove("FRONTEND", List.of("LOW", "MEDIUM")));
                    service.create(input, KEY, actor, null, KEY, 4L);
                },
                () -> {
                    input.setAutoApprove(new AutoApprove("BACKEND", List.of("HIGH")));
                    service.create(input, KEY, actor, null, KEY, 4L);
                },
                () -> {
                    input.setAutoApprove(null);
                    service.create(input, KEY, actor, null, KEY, 4L);
                })) {
            assertThatThrownBy(attempt::run).isInstanceOfSatisfying(BusinessException.class,
                    error -> assertThat(error.getCode()).isEqualTo(409)).hasMessage("IDEMPOTENCY_CONFLICT");
        }
        verify(writer).admit(any(), anyMap(), any(), anyString(), any());
        verify(identities).activeGenerations(List.of("host-1"));
    }

    @Test
    void manualReplayRecognizesACommitBetweenKeyAndActiveSessionReads() {
        var first = service.create(request("host-1"), KEY, actor, null);
        when(scans.findByActorUserIdAndSubmissionKeyDigest(7L, first.getSubmissionKeyDigest()))
                .thenReturn(Optional.empty()).thenReturn(Optional.of(first));
        when(scans.findByActiveSessionId("session-1")).thenReturn(Optional.of(first));

        assertThat(service.create(request("host-1"), KEY, actor, null)).isSameAs(first);
        verify(writer).admit(any(), anyMap(), any(), anyString(), any());
    }

    @Test
    void manualConfirmationLocksEachIdentityInStableOrderBeforeAnyInsert() {
        var leases = new SessionMutationLease();
        var admission = new HostSecurityScanAdmissionWriter(scans, targets, audit, null, identities, leases, null, null, null);
        when(scans.lockOwnedSession("session-1", 7L)).thenReturn(Optional.of("session-1"));
        when(scans.emptyInvestigationTranscript("session-1")).thenReturn(1);
        var expected = new LinkedHashMap<String, Long>();
        expected.put("host-2", 3L);
        expected.put("host-1", 3L);
        when(identities.lock("host-1")).thenReturn(new HostIdentityService.Identity("host-1", 3, true));
        when(identities.lock("host-2")).thenReturn(new HostIdentityService.Identity("host-2", 4, true));
        var pending = scan(null, HostSecurityScanStatus.PENDING);
        pending.setScanType(HostSecurityScanType.MANUAL);
        pending.setSubmissionKeyDigest("5c70b62b14cb8a63b78ed5fbcde3d6df7d33b7840774b1774a75322f87d4446a");
        var confirmation = new Confirmation(KEY, KEY, 1L, null, null, null);
        TransactionSynchronizationManager.initSynchronization();
        try {
            assertThatThrownBy(() -> admission.admit(pending, expected, confirmation, "alice", null))
                    .isInstanceOfSatisfying(BusinessException.class, failure -> assertThat(failure.getCode()).isEqualTo(409))
                    .hasMessage("TARGET_GENERATION_CHANGED");
        } finally {
            TransactionSynchronizationManager.getSynchronizations()
                    .forEach(sync -> sync.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK));
            TransactionSynchronizationManager.clearSynchronization();
        }
        var order = inOrder(identities);
        order.verify(identities).lock("host-1");
        order.verify(identities).lock("host-2");
        verify(scans, never()).saveAndFlush(any());
        verifyNoInteractions(targets, audit);
        assertThat(leases.isHeld("session-1")).isFalse();
    }

    @Test
    void chatUniqueKeyRaceValidatesTheWinnerEvenWhenItsRequestDigestMatches() {
        var input = request("host-1");
        var existing = service.create(input, KEY, actor, null, KEY, 1L);
        clearInvocations(writer);
        var expected = Map.of("host-1", 3L);
        when(scans.findByActorUserIdAndSubmissionKeyDigest(7L, existing.getSubmissionKeyDigest()))
                .thenReturn(Optional.empty()).thenReturn(Optional.of(existing));
        when(writer.admit(any(), eq(expected), any(), anyString(), any()))
                .thenThrow(new DataIntegrityViolationException("concurrent admission"));
        when(targets.findByScanId(42L)).thenReturn(List.of(new HostSecurityScanTarget(42L, "host-1", 4)));
        assertThatThrownBy(() -> service.create(input, KEY, actor, null, KEY, 1L))
                .isInstanceOfSatisfying(BusinessException.class, failure -> assertThat(failure.getCode()).isEqualTo(409))
                .hasMessage("SCAN_TARGET_MISMATCH");
        verify(writer).admit(any(), eq(expected), eq(new Confirmation(KEY, KEY, 1L, null, null, null)), eq("alice"), isNull());
        existing.setActorUserId(8L);
        assertThatThrownBy(() -> service.submitted(KEY, actor))
                .isInstanceOfSatisfying(BusinessException.class, failure -> assertThat(failure.getCode()).isEqualTo(404));
    }

    @Test
    void legacyAliasNeedsItsConfiguredChatModelAndCredentialsOnlyForNewAdmissions() {
        var jdbc = modelDatabase();
        var catalog = new ProviderConnectionRepository(jdbc);
        var resolver = new ProviderConnectionService(catalog, mock(ProviderModelDiscoveryService.class),
                mock(SystemConfigRepository.class), mock(CryptoUtils.class), new ObjectMapper(), mock(ModelOutboundPolicy.class));
        service.setProviders(resolver);
        var input = request("host-1");
        input.setProvider("openai");
        input.setModel("gpt-4o");
        assertThat(resolver.resolveRuntime("openai", "gpt-4o")).isNull();
        Runnable create = () -> service.create(input, KEY, actor, null);
        unavailableModel(create);
        jdbc.update("""
                INSERT INTO system_config(config_key,config_value,config_group)
                VALUES ('ai.openai.model','gpt-4o','ai'),('ai.openai.api-key','  ','ai')
                """);
        unavailableModel(create);
        jdbc.update("UPDATE system_config SET config_value='configured' WHERE config_key='ai.openai.api-key'");
        input.setModel("GPT-4O");
        unavailableModel(create);
        input.setModel("gpt-4o");
        jdbc.update("INSERT INTO system_config(config_key,config_value,config_group) VALUES ('ai.enabled','false','ai')");
        unavailableModel(create);
        jdbc.update("UPDATE system_config SET config_value='true' WHERE config_key='ai.enabled'");
        catalog.insertConnection("conn_live", "Live", null, "OLLAMA", "NONE", "http://localhost:11434", null, 7L);
        unavailableModel(create);
        verifyNoInteractions(writer, identities, audit);

        jdbc.update("UPDATE ai_provider_connection SET enabled=FALSE WHERE id='conn_live'");
        var first = service.create(input, KEY, actor, null);
        when(scans.findByActorUserIdAndSubmissionKeyDigest(7L, first.getSubmissionKeyDigest()))
                .thenReturn(Optional.of(first));
        jdbc.update("DELETE FROM system_config WHERE config_key='ai.openai.api-key'");
        assertThat(service.create(input, KEY, actor, null)).isSameAs(first);
        unavailableModel(() -> service.create(input, "another-scan-key", actor, null));
        verify(writer).admit(any(), anyMap(), any(), anyString(), any());
    }

    private static void unavailableModel(Runnable create) {
        assertThatThrownBy(create::run).isInstanceOfSatisfying(BusinessException.class,
                error -> assertThat(error.getCode()).isEqualTo(400)).hasMessage("SCAN_MODEL_UNAVAILABLE");
    }

    private JdbcTemplate modelDatabase() {
        var jdbc = new JdbcTemplate(new DriverManagerDataSource(
                TemplateH2Database.newUrl(";MODE=MySQL;DATABASE_TO_LOWER=TRUE"), "sa", ""));
        service.setJdbc(jdbc);
        return jdbc;
    }

    private void configureLocalModel() {
        var jdbc = modelDatabase();
        var catalog = new ProviderConnectionRepository(jdbc);
        catalog.insertConnection("conn_local", "Local", null, "OLLAMA", "NONE", "http://localhost:11434", null, 7L);
        catalog.addModel("conn_local", "chosen-model", "Chat", "MANUAL", true, null, null, null, null);
    }

    @Test
    void anUnavailableExplicitModelRejectsNewAdmissionButNotTheOriginalReceipt() {
        configureLocalModel();
        var input = request("host-1");
        input.setProvider("conn_local");
        input.setModel("chosen-model");
        var first = service.create(input, KEY, actor, null);
        when(scans.findByActorUserIdAndSubmissionKeyDigest(7L, first.getSubmissionKeyDigest()))
                .thenReturn(Optional.of(first));
        verify(providers).resolveRuntime("conn_local", "chosen-model");
        clearInvocations(providers);
        when(providers.resolveRuntime("conn_local", "chosen-model")).thenThrow(new BusinessException(409, "DISABLED"));
        assertThat(service.create(input, KEY, actor, null)).isSameAs(first);
        verifyNoInteractions(providers);
        assertThatThrownBy(() -> service.create(input, "new-confirmation-key", actor, null))
                .isInstanceOf(BusinessException.class).hasMessage("DISABLED");
        verify(writer).admit(any(), anyMap(), any(), anyString(), any());
    }

    @Test
    void modelAndEffortBelongToTheOriginalRequest() {
        configureLocalModel();
        var input = request("host-1");
        input.setProvider("conn_local");
        input.setModel("chosen-model");
        input.setReasoningEffort("medium");
        var first = service.create(input, KEY, actor, null);
        assertThat(first.getRequestSnapshotJson()).contains("\"provider\":\"conn_local\"",
                "\"model\":\"chosen-model\"", "\"reasoningEffort\":\"medium\"");
        when(scans.findByActorUserIdAndSubmissionKeyDigest(eq(7L), anyString())).thenReturn(Optional.of(first));
        input.setReasoningEffort("high");
        assertThatThrownBy(() -> service.create(input, KEY, actor, null))
                .isInstanceOfSatisfying(BusinessException.class, error -> assertThat(error.getCode()).isEqualTo(409));
        input.setReasoningEffort("unknown");
        assertThatThrownBy(() -> service.create(input, KEY, actor, null))
                .isInstanceOfSatisfying(BusinessException.class, error -> assertThat(error.getCode()).isEqualTo(400));
        verify(writer).admit(any(), anyMap(), any(), anyString(), any());
    }

    @Test
    @DisplayName("same Idempotency-Key with a different request is a 409 conflict")
    void sameKeyDifferentRequestConflicts() {
        HostSecurityScan existing = new HostSecurityScan();
        existing.setRequestDigest("0".repeat(64));
        when(scans.findByActorUserIdAndSubmissionKeyDigest(eq(7L), anyString()))
                .thenReturn(Optional.of(existing));

        assertThatThrownBy(() -> service.create(request("host-1"), KEY, actor, null))
                .isInstanceOf(BusinessException.class)
                .extracting(failure -> ((BusinessException) failure).getCode())
                .isEqualTo(409);
        verifyNoInteractions(writer);
    }

    @Test
    @DisplayName("one session cannot admit a second active scan")
    void oneActiveScanPerSession() {
        HostSecurityScan existing = new HostSecurityScan();
        existing.setId(9L);
        when(scans.findByActiveSessionId("session-1")).thenReturn(Optional.of(existing));

        assertThatThrownBy(() -> service.create(request("host-1"), KEY, actor, null))
                .isInstanceOf(BusinessException.class)
                .extracting(failure -> ((BusinessException) failure).getCode())
                .isEqualTo(409);
        verifyNoInteractions(writer);
    }

    @Test
    @DisplayName("target admission depends on its live connection and generation")
    void admissionDoesNotRequireBoundAuthentication() {
        assertThat(service.create(request("host-1"), KEY, actor, null).getId()).isEqualTo(42L);
        verify(agentConnections).isConnected("host-1");
    }

    @Test
    @DisplayName("an offline target is rejected before admission")
    void offlineTargetRejected() {
        when(agentConnections.isConnected("host-1")).thenReturn(false);

        assertThatThrownBy(() -> service.create(request("host-1"), KEY, actor, null))
                .isInstanceOfSatisfying(BusinessException.class, failure -> {
                    assertThat(failure.getCode()).isEqualTo(409);
                    assertThat(failure.getMessage()).contains("TARGET_NOT_CONNECTED: host-1");
                });
        verifyNoInteractions(writer);
    }

    @Test
    @DisplayName("target without an active generation is rejected before persistence")
    void inactiveTargetRejected() {
        when(identities.activeGenerations(List.of("host-1"))).thenReturn(Map.of());

        assertThatThrownBy(() -> service.create(request("host-1"), KEY, actor, null))
                .isInstanceOf(BusinessException.class)
                .extracting(failure -> ((BusinessException) failure).getCode())
                .isEqualTo(400);
        verifyNoInteractions(writer);
    }

    @Test
    @DisplayName("duplicate target ids are collapsed before generation resolution")
    void duplicateTargetsCollapsed() {
        service.create(request("host-1", "host-1"), KEY, actor, null);

        verify(writer).admit(any(), eq(Map.of("host-1", 3L)), any(), anyString(), any());
    }

    @Test
    @DisplayName("missing or malformed Idempotency-Key is a 400")
    void invalidKeyRejected() {
        assertThatThrownBy(() -> service.create(request("host-1"), null, actor, null))
                .isInstanceOf(BusinessException.class)
                .extracting(failure -> ((BusinessException) failure).getCode())
                .isEqualTo(400);
        assertThatThrownBy(() -> service.create(request("host-1"), "short", actor, null))
                .isInstanceOf(BusinessException.class)
                .extracting(failure -> ((BusinessException) failure).getCode())
                .isEqualTo(400);
        verifyNoInteractions(writer);
    }

    @Test
    @DisplayName("first finding write marks a pending scan RUNNING once and audits the start")
    void markRunningStartsPendingScan() {
        HostSecurityScan scan = scan(42L, HostSecurityScanStatus.PENDING);
        when(scans.findById(42L)).thenReturn(Optional.of(scan));

        HostSecurityScan running = service.markRunning(42L, 7L, "127.0.0.1");

        assertThat(running.getStatus()).isEqualTo(HostSecurityScanStatus.RUNNING);
        assertThat(running.getStartedAt()).isNotNull();
        assertThat(running.getActiveSessionId()).isEqualTo("session-1");
        verify(scans).save(scan);
        verify(audit).logSync(eq(7L), eq("alice"), eq("SECURITY_SCAN_START"),
                eq("host_security_scan"), eq("42"), eq("from=PENDING"), eq("127.0.0.1"), eq("success"));

        service.markRunning(42L, 7L, "127.0.0.1");
        verify(scans, times(1)).save(scan);
        verify(audit, times(1)).logSync(eq(7L), anyString(), eq("SECURITY_SCAN_START"),
                anyString(), anyString(), anyString(), any(), anyString());
    }

    @Test
    @DisplayName("markRunning rejects another actor and a finished scan")
    void markRunningRejectsActorAndTerminal() {
        HostSecurityScan scan = scan(42L, HostSecurityScanStatus.PENDING);
        when(scans.findById(42L)).thenReturn(Optional.of(scan));

        assertThatThrownBy(() -> service.markRunning(42L, 8L, null))
                .isInstanceOf(BusinessException.class)
                .extracting(failure -> ((BusinessException) failure).getCode())
                .isEqualTo(403);

        scan.setStatus(HostSecurityScanStatus.COMPLETED);
        assertThatThrownBy(() -> service.markRunning(42L, 7L, null))
                .isInstanceOf(BusinessException.class)
                .extracting(failure -> ((BusinessException) failure).getCode())
                .isEqualTo(409);
        verify(scans, never()).save(any());
        verifyNoInteractions(audit);
    }

    @Test
    @DisplayName("manual finish fails closed without evidence and clears the active session binding")
    void finishWithoutEvidenceClearsActiveSessionWithoutCompletion() {
        HostSecurityScan scan = scan(42L, HostSecurityScanStatus.PENDING);
        scan.setCoverage("NOT_STARTED");
        when(scans.lockById(42L)).thenReturn(Optional.of(scan));
        HostSecurityScanTarget first = new HostSecurityScanTarget(42L, "host-1", 3L);
        HostSecurityScanTarget second = new HostSecurityScanTarget(42L, "host-2", 3L);
        second.setState(HostSecurityScanTargetState.RUNNING);
        assertThat(first.getState()).isEqualTo(HostSecurityScanTargetState.PENDING);
        assertThat(second.getState()).isEqualTo(HostSecurityScanTargetState.RUNNING);
        when(targets.findByScanId(42L)).thenReturn(List.of(first, second));

        HostSecurityScan finished = service.finish(42L, actor, HostSecurityScanStatus.COMPLETED, "127.0.0.1");

        assertThat(finished.getStatus()).isEqualTo(HostSecurityScanStatus.FAILED);
        assertThat(finished.getActiveSessionId()).isNull();
        assertThat(finished.getFinishedAt()).isNotNull();
        assertThat(finished.getCoverage()).isEqualTo("NOT_STARTED");
        assertThat(first.getState()).isEqualTo(HostSecurityScanTargetState.FAILED);
        assertThat(second.getState()).isEqualTo(HostSecurityScanTargetState.FAILED);
        verify(targets).saveAll(List.of(first, second));
        verify(scans).saveAndFlush(scan);
        verify(audit).log(eq(7L), eq("alice"), eq("SECURITY_SCAN_FINISH"),
                eq("host_security_scan"), eq("42"), eq("from=PENDING;to=FAILED;targets=FAILED;reason=completion-without-target-evidence"),
                eq("127.0.0.1"), eq("success"));
    }

    @Test
    @DisplayName("cancelled finish cancels every target but keeps the active session cleared")
    void finishCancelledTargets() {
        HostSecurityScan scan = scan(42L, HostSecurityScanStatus.PENDING);
        when(scans.lockById(42L)).thenReturn(Optional.of(scan));
        HostSecurityScanTarget target = new HostSecurityScanTarget(42L, "host-1", 3L);
        when(targets.findByScanId(42L)).thenReturn(List.of(target));

        HostSecurityScan finished = service.finish(42L, actor, HostSecurityScanStatus.CANCELLED, null);

        assertThat(finished.getStatus()).isEqualTo(HostSecurityScanStatus.CANCELLED);
        assertThat(finished.getActiveSessionId()).isNull();
        assertThat(target.getState()).isEqualTo(HostSecurityScanTargetState.CANCELLED);
        verify(targets).saveAll(List.of(target));
        verify(audit).log(eq(7L), eq("alice"), eq("SECURITY_SCAN_FINISH"),
                eq("host_security_scan"), eq("42"), eq("from=PENDING;to=CANCELLED;targets=CANCELLED"),
                isNull(), eq("success"));
    }

    @Test
    @DisplayName("an active investigation must be stopped before its record can be archived")
    void finishRejectsActiveScan() {
        HostSecurityScan scan = scan(42L, HostSecurityScanStatus.RUNNING);
        when(scans.lockById(42L)).thenReturn(Optional.of(scan));

        assertThatThrownBy(() -> service.finish(42L, actor, HostSecurityScanStatus.CANCELLED, null))
                .isInstanceOf(BusinessException.class)
                .extracting(failure -> ((BusinessException) failure).getCode())
                .isEqualTo(409);
        verify(scans, never()).saveAndFlush(any());
    }

    @Test
    @DisplayName("lifecycle transitions for a missing scan are a 404")
    void lifecycleMissingScanIs404() {
        when(scans.findById(99L)).thenReturn(Optional.empty());
        assertThatThrownBy(() -> service.markRunning(99L, 7L, null))
                .isInstanceOf(BusinessException.class)
                .extracting(failure -> ((BusinessException) failure).getCode())
                .isEqualTo(404);
        assertThatThrownBy(() -> service.finish(99L, actor, HostSecurityScanStatus.CANCELLED, null))
                .isInstanceOf(BusinessException.class)
                .extracting(failure -> ((BusinessException) failure).getCode())
                .isEqualTo(404);
    }

    @Test
    @DisplayName("finish requires the scan actor, a live scan and an allowed terminal status")
    void finishGuards() {
        HostSecurityScan scan = scan(42L, HostSecurityScanStatus.RUNNING);
        when(scans.lockById(42L)).thenReturn(Optional.of(scan));

        assertThatThrownBy(() -> service.finish(42L, new ActiveUser(8L, "bob"),
                HostSecurityScanStatus.CANCELLED, null))
                .isInstanceOf(BusinessException.class)
                .extracting(failure -> ((BusinessException) failure).getCode())
                .isEqualTo(403);
        assertThatThrownBy(() -> service.finish(42L, actor,
                HostSecurityScanStatus.PARTIAL, null))
                .isInstanceOf(BusinessException.class)
                .extracting(failure -> ((BusinessException) failure).getCode())
                .isEqualTo(400);

        scan.setStatus(HostSecurityScanStatus.CANCELLED);
        assertThatThrownBy(() -> service.finish(42L, actor,
                HostSecurityScanStatus.COMPLETED, null))
                .isInstanceOf(BusinessException.class)
                .extracting(failure -> ((BusinessException) failure).getCode())
                .isEqualTo(409);
        verify(scans, never()).saveAndFlush(any());
        verifyNoInteractions(audit);
    }


    @Test
    @DisplayName("resume requires the actor and an exact, proven failed manual attempt")
    void resumeFailsClosedWithoutAnAuthoritativeFailedRun() {
        HostSecurityScan scan = scan(42L, HostSecurityScanStatus.FAILED);
        scan.setScanType(HostSecurityScanType.MANUAL);
        scan.setAiRunId("run-old");
        scan.setAiTurnId("turn-old");
        scan.setActiveSessionId(null);
        scan.setFinishedAt(java.time.LocalDateTime.now());
        when(scans.findById(42L)).thenReturn(Optional.of(scan));
        assertThatThrownBy(() -> service.resume(42L, "run-old", new ActiveUser(8L, "bob"), null))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getCode()).isEqualTo(403));
        assertThatThrownBy(() -> service.resume(42L, "run-old", actor, null))
                .isInstanceOf(BusinessException.class).hasMessage("SCAN_NOT_RESUMABLE");
        verifyNoInteractions(targets, writer, audit);
    }

    @Test
    void evenAnExactTurnReplayCannotReviveATerminalScan() {
        var scan = scan(42L, HostSecurityScanStatus.FAILED);
        scan.setAiTurnId("turn-old");
        scan.setAiRunId("run-old");
        scan.setActiveSessionId(null);
        var finished = java.time.LocalDateTime.now();
        scan.setFinishedAt(finished);
        when(scans.lockById(42L)).thenReturn(Optional.of(scan));
        service.markTurnRunning(42L, "run-new", "turn-old", "chat-event");
        assertThat(scan.getStatus()).isEqualTo(HostSecurityScanStatus.FAILED);
        assertThat(scan.getAiRunId()).isEqualTo("run-old");
        assertThat(scan.getActiveSessionId()).isNull();
        assertThat(scan.getFinishedAt()).isEqualTo(finished);
        verifyNoInteractions(targets, audit);
    }

    private static AiChatSession session(String id, Long userId) {
        AiChatSession session = new AiChatSession();
        session.setId(id);
        session.setUserId(userId);
        session.setTitle("session");
        return session;
    }

    private static HostSecurityScan scan(Long id, HostSecurityScanStatus status) {
        HostSecurityScan scan = new HostSecurityScan();
        scan.setId(id);
        scan.setScanType(HostSecurityScanType.MANUAL);
        scan.setActorUserId(7L);
        scan.setAiSessionId("session-1");
        scan.setActiveSessionId("session-1");
        scan.setStatus(status);
        return scan;
    }

    private static HostSecurityScanCreateRequest request(String... targets) {
        HostSecurityScanCreateRequest request = new HostSecurityScanCreateRequest();
        request.setAiSessionId("session-1");
        request.setObjective("Investigate the suspicious service");
        request.setScope("Local host only");
        request.setTargetAgentIds(List.of(targets));
        return request;
    }
}
