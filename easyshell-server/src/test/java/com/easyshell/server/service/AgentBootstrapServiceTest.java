package com.easyshell.server.service;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.dto.AgentRegisterRequest;
import com.easyshell.server.model.entity.Agent;
import com.easyshell.server.repository.AgentEnrollmentTokenRepository;
import com.easyshell.server.repository.AgentRepository;
import com.easyshell.server.repository.HostCredentialRepository;
import com.easyshell.server.repository.MetricSnapshotRepository;
import com.easyshell.server.repository.SystemConfigRepository;
import com.easyshell.server.security.AgentCredentialGenerationValidator;
import com.easyshell.server.service.impl.AgentServiceImpl;
import com.easyshell.server.service.provision.HostProvisionSettings;
import com.easyshell.server.service.provision.JschHostProvisionTransport;
import com.easyshell.server.util.CryptoUtils;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.easyshell.server.support.TemplateH2Database;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** H2/MySQL-mode evidence for bootstrap token lifecycle, bound allocation, switching and config. */
class AgentBootstrapServiceTest {

    private DriverManagerDataSource ds;
    private JdbcTemplate jdbc;
    private TransactionTemplate tx;
    private AgentRepository agents;
    private HostCredentialRepository credentials;
    private HostIdentityService identities;
    private AgentEnrollmentTokenService enrollmentTokens;
    private CryptoUtils crypto;
    private AgentServerUrlService serverUrls;
    private AgentBootstrapArtifacts artifacts;
    private AgentBootstrapService bootstrap;
    private final Map<String, Agent> stored = new HashMap<>();

    @BeforeEach
    void setUp() {
        String url = TemplateH2Database.newUrl(";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
        ds = new DriverManagerDataSource(url, "sa", "");
        jdbc = new JdbcTemplate(ds);
        tx = new TransactionTemplate(new DataSourceTransactionManager(ds));

        agents = mock(AgentRepository.class);
        when(agents.findById(anyString())).thenAnswer(invocation -> Optional.ofNullable(stored.get(invocation.getArgument(0))));
        when(agents.save(any(Agent.class))).thenAnswer(invocation -> {
            Agent agent = invocation.getArgument(0);
            stored.put(agent.getId(), agent);
            persist(agent);
            return agent;
        });
        credentials = mock(HostCredentialRepository.class);
        identities = new HostIdentityService(jdbc, agents);
        enrollmentTokens = new AgentEnrollmentTokenService(new AgentEnrollmentTokenRepository(jdbc));
        crypto = new CryptoUtils();
        ReflectionTestUtils.setField(crypto, "encryptionKey", "bootstrap-test-encryption-key-0123456789");
        crypto.init();
        SystemConfigRepository configs = mock(SystemConfigRepository.class);
        when(configs.findByConfigKey(anyString())).thenReturn(Optional.empty());
        serverUrls = new AgentServerUrlService(configs, "http://127.0.0.1:18080");
        artifacts = mock(AgentBootstrapArtifacts.class);
        when(artifacts.sha256(anyString())).thenReturn("a".repeat(64));
        bootstrap = new AgentBootstrapService(jdbc, agents, credentials, identities, enrollmentTokens, crypto,
                serverUrls, artifacts, mock(AuditLogService.class));
        ReflectionTestUtils.setField(bootstrap, "allowInsecureHttp", true);
    }

    @Test
    void recoveryPreservesAuthenticationModeAndIssuesTheMatchingOneTimeCredential() throws Exception {
        seedHost("ag_legacy_recovery", 3, false, 0, null);
        seedHost("ag_bound_recovery", 3, true, 0, null);
        var pair = java.security.KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var keys = new AgentBoundKeyService(jdbc, enrollmentTokens);
        var enrollment = new AgentIdentityEnrollmentService(identities, agents, null, enrollmentTokens,
                keys, null, null, jdbc);
        tx.executeWithoutResult(status -> {
            var legacy = bootstrap.createRecovery("ag_legacy_recovery", 7L, "tester");
            assertEquals("legacy", legacy.mode());
            assertEquals(4L, legacy.generation());
            assertEquals("REBIND", legacy.operation());
            bootstrap.consumeForLegacyRegistration(legacy.token(), legacy.agentId());
            assertEquals("WAITING", bootstrap.status(legacy.agentId(), legacy.id()).status());
            assertThrows(BusinessException.class, () -> bootstrap.consumeForLegacyRegistration(legacy.token(), legacy.agentId()));
            bootstrap.acceptAuthenticatedReconnect(legacy.agentId(), legacy.generation(), "legacy", AgentBootstrapService.hash(legacy.token()));
            assertEquals("WAITING", bootstrap.status(legacy.agentId(), legacy.id()).status());
            bootstrap.recordInstallerVerification(legacy.token(), null);
            assertEquals("COMPLETED", bootstrap.status(legacy.agentId(), legacy.id()).status());

            var bound = bootstrap.createRecovery("ag_bound_recovery", 7L, "tester");
            assertEquals("bound", bound.mode());
            assertEquals(4L, bound.generation());
            assertEquals("REBIND", bound.operation());
            assertFalse(new AgentCredentialGenerationValidator(null, jdbc).permitsLegacy(bound.agentId()));
            assertThrows(IllegalArgumentException.class,
                    () -> keys.challenge(bound.agentId(), 3L, Instant.now().plusSeconds(30)));
            var bind = new com.easyshell.server.model.dto.AgentIdentityRequests.Bind();
            bind.agentId = bound.agentId();
            bind.generation = bound.generation();
            bind.enrollmentToken = bootstrap.bootstrapConfig(bound.token(), "amd64").enrollmentToken();
            byte[] publicKey = pair.getPublic().getEncoded();
            bind.publicKey = java.util.Base64.getEncoder().encodeToString(publicKey);
            try {
                var signer = java.security.Signature.getInstance("Ed25519");
                signer.initSign(pair.getPrivate());
                signer.update(AgentBoundKeyService.bindingSigningInput(bind.agentId, bind.generation, bind.enrollmentToken, publicKey));
                bind.signature = java.util.Base64.getEncoder().encodeToString(signer.sign());
            } catch (java.security.GeneralSecurityException unexpected) {
                throw new AssertionError(unexpected);
            }
            enrollment.bind(bind);
            assertEquals("WAITING", bootstrap.status(bound.agentId(), bound.id()).status());
            assertNotNull(keys.challenge(bound.agentId(), 4L, Instant.now().plusSeconds(30)));
            assertThrows(BusinessException.class, () -> bootstrap.consumeForLegacyRegistration(bound.token(), bound.agentId()));
        });
    }

    @Test
    void staleManualRequestsCannotIssueTokensOrReserveTheReplacementHost() {
        seedHost("ag_replaced", 4, false, 1, null);
        seedManagedInstall("ag_replaced");
        var old = new ReviewedHost("ag_replaced", 3L);
        tx.executeWithoutResult(status -> {
            assertChanged(() -> bootstrap.createModeSwitch(old, "bound", true, 7L, "tester", null));
            assertChanged(() -> bootstrap.createConnectionMigration(old, "https://next.example.test", true, 7L, "tester"));
        });
        verifyNoInteractions(artifacts);
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM agent_enrollment_token WHERE agent_id='ag_replaced'", Integer.class));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM agent_bootstrap_session WHERE agent_id='ag_replaced'", Integer.class));
        assertNull(jdbc.queryForObject("SELECT lifecycle_session_id FROM host_credential WHERE id=71", String.class));
    }

    @Test
    void rotationDuringManagedPreflightRejectsAdmissionWithoutReservationOrInstaller() throws Exception {
        seedHost("ag_move", 3, false, 1, null);
        seedManagedInstall("ag_move");
        jdbc.update("UPDATE host_credential SET ssh_password_encrypted='encrypted' WHERE id=71");
        var transport = mock(JschHostProvisionTransport.class);
        when(transport.runShell(any(), contains("/api/health"), eq(20_000), anyString())).thenAnswer(call -> {
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
            jdbc.update("UPDATE host_identity SET generation=4 WHERE agent_id='ag_move'");
            return "ok";
        });
        var lifecycle = new ManagedHostLifecycleService(jdbc, mock(HostProvisionSettings.class), transport,
                bootstrap, tx.getTransactionManager());
        assertChanged(() -> lifecycle.migrate(new ReviewedHost("ag_move", 3L), "https://next.example.test",
                true, 7L, "tester", create -> tx.execute(status -> create.get())));
        verify(transport).runShell(any(), contains("/api/health"), eq(20_000), anyString());
        verifyNoMoreInteractions(transport);
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM agent_bootstrap_session WHERE agent_id='ag_move'", Integer.class));
        assertNull(jdbc.queryForObject("SELECT lifecycle_session_id FROM host_credential WHERE id=71", String.class));
    }

    @Test
    void staleOrInactiveConfigWritesLeaveTheReplacementOverrideAndAuditUntouched() {
        seedHost("ag_cfg", 4, false, 0, null);
        var audit = mock(AuditLogService.class);
        var config = new AgentConfigService(jdbc, mock(SystemConfigService.class),
                serverUrls, audit, new ObjectMapper());
        String original = "{\"logLevel\":\"info\"}";
        jdbc.update("INSERT INTO agent_config_override(agent_id,config_json,updated_by,updated_at) "
                + "VALUES('ag_cfg',?,8,CURRENT_TIMESTAMP(6))", original);
        var edits = Map.<String, Object>of("logLevel", "debug");
        tx.executeWithoutResult(status -> {
            assertChanged(() -> config.updateHostConfig(new ReviewedHost("ag_cfg", 3L), edits, 7L, "tester"));
            jdbc.update("UPDATE host_identity SET active=0 WHERE agent_id='ag_cfg'");
            assertChanged(() -> config.updateHostConfig(new ReviewedHost("ag_cfg", 4L), edits, 7L, "tester"));
        });
        verifyNoInteractions(audit);
        assertEquals(original, jdbc.queryForObject("SELECT config_json FROM agent_config_override WHERE agent_id='ag_cfg'", String.class));
    }

    private static void assertChanged(Runnable action) {
        var failure = assertThrows(BusinessException.class, action::run);
        assertEquals(409, failure.getCode());
        assertEquals("HOST_GENERATION_CHANGED", failure.getErrorCode());
    }

    @Test
    void migrationCompletionIsScopedToTheExpectedAgentModeAndGeneration() {
        seedHost("ag_bound_move", 3, true, 0, null);
        tx.executeWithoutResult(status -> {
            var move = bootstrap.createConnectionMigration(new ReviewedHost("ag_bound_move", 3L),
                    "https://next.example.test", true, 7L, "tester");
            assertEquals("bound", move.mode());
            assertEquals(3L, move.generation());
            assertEquals(bootstrap.migrationProof(move.id()), bootstrap.bootstrapConfig(move.token(), "amd64").migrationProof());
            String proof = AgentBootstrapService.hash(move.token());
            bootstrap.recordInstallerVerification(move.token(), null);
            bootstrap.acceptAuthenticatedReconnect(move.agentId(), 2L, "bound", proof);
            bootstrap.acceptAuthenticatedReconnect(move.agentId(), 3L, "legacy", proof);
            bootstrap.acceptAuthenticatedReconnect(move.agentId(), 3L, "bound", "f".repeat(64));
            assertEquals("WAITING", bootstrap.migrationStatusForInstaller(move.token()));
            bootstrap.acceptAuthenticatedReconnect(move.agentId(), 3L, "bound", proof);
            assertEquals("COMPLETED", bootstrap.failMigrationFromInstaller(move.token(), true));
        });
    }

    @Test
    void managedMigrationKeepsReservationUntilRollbackIsSettledOrSessionExpires() {
        String agentId = "ag_managed_move";
        seedHost(agentId, 3, true, 0, null);
        var target = seedManagedInstall(agentId);
        var host = new ReviewedHost(agentId, 3L);
        var move = tx.execute(status -> bootstrap.createManagedConnectionMigration(host,
                "https://next.example.test", true, 7L, "tester", target));
        assertEquals("FAILED", tx.execute(status -> bootstrap.failMigrationFromInstaller(move.token(), false)));
        assertEquals(move.id(), jdbc.queryForObject("SELECT lifecycle_session_id FROM host_credential WHERE id=71", String.class));
        assertEquals("FAILED", tx.execute(status -> bootstrap.failMigrationFromInstaller(move.token(), true)));
        assertNull(jdbc.queryForObject("SELECT lifecycle_session_id FROM host_credential WHERE id=71", String.class));

        var retry = tx.execute(status -> bootstrap.createManagedConnectionMigration(host,
                "https://next.example.test", true, 7L, "tester", target));
        assertEquals("FAILED", tx.execute(status -> bootstrap.failMigrationFromInstaller(move.token(), true)));
        assertEquals(retry.id(), jdbc.queryForObject("SELECT lifecycle_session_id FROM host_credential WHERE id=71", String.class));
        assertEquals("FAILED", tx.execute(status -> bootstrap.failMigrationFromInstaller(retry.token(), false)));
        jdbc.update("UPDATE agent_bootstrap_session SET expires_at=? WHERE id=?", Timestamp.from(Instant.now().minusSeconds(1)), retry.id());
        tx.executeWithoutResult(status -> bootstrap.expireStale());
        assertNull(jdbc.queryForObject("SELECT lifecycle_session_id FROM host_credential WHERE id=71", String.class));
        assertEquals("FAILED", bootstrap.status(agentId, retry.id()).status());
    }

    @Test
    void cancelsOnlyTheMatchingManualCommandWithoutExecutionEvidence() {
        seedHost("ag_rebind", 1, false, 0, null);
        seedHost("ag_reinstall", 1, true, 0, null);
        seedManagedInstall("ag_rebind");
        var recovery = tx.execute(status -> bootstrap.createRecovery("ag_rebind", 7L, "tester"));
        var reinstall = tx.execute(status -> bootstrap.createReinstall("ag_reinstall", 7L, "tester"));
        assertEquals(List.of(recovery.id()), bootstrap.pendingManualCommands("ag_rebind").stream().map(AgentBootstrapService.SessionView::id).toList());
        assertEquals(recovery.id(), jdbc.queryForObject("SELECT lifecycle_session_id FROM host_credential WHERE id=71", String.class));
        assertEquals(404, assertThrows(BusinessException.class, () -> tx.executeWithoutResult(status ->
                bootstrap.cancelPendingManualCommand("ag_rebind", reinstall.id(), 7L, "tester"))).getCode());

        tx.executeWithoutResult(status -> bootstrap.recordInstallerVerification(reinstall.token(), null));
        assertTrue(bootstrap.pendingManualCommands("ag_reinstall").isEmpty());
        assertEquals(409, assertThrows(BusinessException.class, () -> tx.executeWithoutResult(status ->
                bootstrap.cancelPendingManualCommand("ag_reinstall", reinstall.id(), 7L, "tester"))).getCode());
        assertEquals("WAITING", bootstrap.status("ag_reinstall", reinstall.id()).status());

        tx.executeWithoutResult(status -> bootstrap.cancelPendingManualCommand("ag_rebind", recovery.id(), 7L, "tester"));
        assertEquals("CANCELLED", bootstrap.status("ag_rebind", recovery.id()).status());
        assertNull(jdbc.queryForObject("SELECT lifecycle_session_id FROM host_credential WHERE id=71", String.class));
        assertEquals(recovery.generation(), identities.activeGeneration("ag_rebind").orElseThrow());
        assertThrows(BusinessException.class, () -> tx.executeWithoutResult(status ->
                bootstrap.consumeForLegacyRegistration(recovery.token(), recovery.agentId())));
    }

    @Test
    void expiredMigrationDoesNotBlockOfflineReinstallWithDifferentDatabaseTimezone() {
        seedHost("ag_edge", 2, false, 0, null);
        var runtime = new AgentRuntimeService(new ObjectMapper(), jdbc);
        tx.executeWithoutResult(status -> {
            jdbc.execute("SET TIME ZONE '-08:00'");
            var migration = bootstrap.createConnectionMigration(new ReviewedHost("ag_edge", 2L),
                    "http://new.example.test", true, 7L, "tester");
            var agent = stored.get("ag_edge");
            runtime.enrich(agent);
            assertTrue(agent.getLifecyclePending());
            assertThrows(BusinessException.class, () -> bootstrap.createReinstall("ag_edge", 7L, "tester"));

            jdbc.update("UPDATE agent_bootstrap_session SET expires_at=? WHERE id=?",
                    Timestamp.from(Instant.now().minusSeconds(10)), migration.id());
            assertEquals("EXPIRED", bootstrap.status("ag_edge", migration.id()).status());
            runtime.enrich(agent);
            assertFalse(agent.getLifecyclePending());
            assertEquals("REINSTALL", bootstrap.createReinstall("ag_edge", 7L, "tester").operation());
        });
    }

    @Test
    void legacyTokenHasTtlAndIsSingleUseAndBoundToAgent() {
        var created = tx.execute(status -> bootstrap.createInstallSession("legacy", "edge-1", "INSTALL", 7L, "tester"));
        assertNotNull(created);
        assertTrue(created.token().matches("[A-Za-z0-9_-]{43}"));
        assertTrue(created.command().contains("X-EasyShell-Bootstrap: " + created.token()));
        assertFalse(created.command().contains("?token="));
        assertEquals(AgentBootstrapService.hash(created.token()),
                jdbc.queryForObject("SELECT token_hash FROM agent_bootstrap_session WHERE id=?", String.class, created.id()));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM agent WHERE id=?", Integer.class, created.agentId()));

        BusinessException wrongAgent = assertThrows(BusinessException.class,
                () -> tx.executeWithoutResult(status -> bootstrap.consumeForLegacyRegistration(created.token(), "ag_other")));
        assertEquals(401, wrongAgent.getCode());

        tx.executeWithoutResult(status -> bootstrap.consumeForLegacyRegistration(created.token(), created.agentId()));
        assertEquals("CONSUMED", jdbc.queryForObject("SELECT status FROM agent_bootstrap_session WHERE id=?",
                String.class, created.id()));
        assertThrows(BusinessException.class,
                () -> tx.executeWithoutResult(status -> bootstrap.consumeForLegacyRegistration(created.token(), created.agentId())));

        var second = tx.execute(status -> bootstrap.createInstallSession("legacy", null, "INSTALL", 7L, "tester"));
        jdbc.update("UPDATE agent_bootstrap_session SET expires_at=? WHERE id=?",
                Timestamp.from(Instant.now().minusSeconds(1)), second.id());
        assertThrows(BusinessException.class,
                () -> tx.executeWithoutResult(status -> bootstrap.consumeForLegacyRegistration(second.token(), second.agentId())));
    }

    @Test
    void boundInstallCreatesOfflinePendingAgentAndEncryptedEnrollment() {
        var created = tx.execute(status -> bootstrap.createInstallSession("bound", "edge-2", "INSTALL", 7L, "tester"));
        assertEquals(0, jdbc.queryForObject("SELECT status FROM agent WHERE id=?", Integer.class, created.agentId()));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM agent WHERE status=1", Integer.class));
        assertEquals(1, jdbc.queryForObject("SELECT generation FROM host_identity WHERE agent_id=? AND active=1",
                Long.class, created.agentId()));
        String encrypted = jdbc.queryForObject("SELECT secret_encrypted FROM agent_bootstrap_session WHERE id=?",
                String.class, created.id());
        assertTrue(encrypted.startsWith("v2:"));
        assertTrue(crypto.decrypt(encrypted).matches("[A-Za-z0-9_-]{43}"));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM agent_enrollment_token WHERE agent_id=? AND consumed_at IS NULL",
                Integer.class, created.agentId()));

        var config = tx.execute(status -> bootstrap.bootstrapConfig(created.token(), "amd64"));
        assertNotNull(config);
        assertEquals("bound", config.mode());
        assertTrue(config.allowInsecureHttp());
        assertNotNull(config.enrollmentToken());
        assertTrue(config.warnings().stream().anyMatch(warning -> warning.startsWith("BOUND_HTTP_INSECURE")));
        assertEquals("a".repeat(64), config.artifactSha256());

        tx.executeWithoutResult(status -> bootstrap.cancel(created.id(), 7L, "tester"));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM agent WHERE id=?", Integer.class, created.agentId()));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM host_identity WHERE agent_id=?", Integer.class, created.agentId()));
    }

    @Test
    void bootstrapRegistrationCannotResurrectRetiredIdentity() {
        AgentCredentialGenerationValidator validator = mock(AgentCredentialGenerationValidator.class);
        when(validator.permitsLegacyLocked(anyString())).thenReturn(true);
        AgentServiceImpl service = new AgentServiceImpl(agents, mock(MetricSnapshotRepository.class), identities,
                validator, mock(AgentCredentialGate.class), mock(AuditLogService.class), mock(AgentRuntimeService.class));
        jdbc.update("INSERT INTO host_identity(agent_id, generation, active) VALUES('ag_retired', 5, 0)");
        String token = "b".repeat(43);
        insertLegacySession("ag_retired", token);
        AgentRegisterRequest request = new AgentRegisterRequest();
        request.setAgentId("ag_retired");
        request.setHostname("retired-host");
        request.setIp("192.0.2.1");
        BusinessException rejected = assertThrows(BusinessException.class, () -> tx.executeWithoutResult(status -> {
            bootstrap.consumeForLegacyRegistration(token, "ag_retired");
            service.register(request, "192.0.2.1", RegistrationAuthority.bootstrap());
        }));
        assertEquals(409, rejected.getCode());
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM agent WHERE id='ag_retired'", Integer.class));
    }

    @Test
    void modeSwitchRetiresTheBoundIdentityOnlyWhenTheNewAgentRegisters() {
        seedHost("ag_bound", 2, true, 0, null);
        var created = tx.execute(status -> bootstrap.createModeSwitch(new ReviewedHost("ag_bound", 2L),
                "legacy", true, 7L, "tester", null));
        assertEquals("legacy", created.mode());
        assertEquals("SWITCH_MODE", created.operation());
        assertEquals(2L, jdbc.queryForObject("SELECT generation FROM host_identity WHERE agent_id='ag_bound'", Long.class));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM agent_bound_key WHERE agent_id='ag_bound'", Integer.class));
        tx.executeWithoutResult(status -> {
            bootstrap.consumeForLegacyRegistration(created.token(), created.agentId());
            status.setRollbackOnly();
        });
        assertEquals(2L, jdbc.queryForObject("SELECT generation FROM host_identity WHERE agent_id='ag_bound'", Long.class));
        tx.executeWithoutResult(status -> bootstrap.consumeForLegacyRegistration(created.token(), created.agentId()));
        assertEquals(3L, jdbc.queryForObject("SELECT generation FROM host_identity WHERE agent_id='ag_bound'", Long.class));
        assertEquals(3L, bootstrap.status(created.agentId(), created.id()).generation());
        tx.executeWithoutResult(status -> {
            bootstrap.recordInstallerVerification(created.token(), null);
            bootstrap.acceptAuthenticatedReconnect(created.agentId(), 3L, "legacy", AgentBootstrapService.hash(created.token()));
        });
        assertEquals("COMPLETED", bootstrap.status(created.agentId(), created.id()).status());
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM agent_bound_key WHERE agent_id='ag_bound'", Integer.class));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM agent_key_challenge WHERE agent_id='ag_bound'", Integer.class));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM agent_enrollment_token WHERE agent_id='ag_bound' AND consumed_at IS NULL", Integer.class));

        seedHost("ag_online", 4, true, 1, java.time.LocalDateTime.now());
        var online = tx.execute(status -> bootstrap.createModeSwitch(new ReviewedHost("ag_online", 4L),
                "legacy", true, 7L, "tester", null));
        assertEquals("legacy", online.mode());
        tx.executeWithoutResult(status -> bootstrap.cancel(online.id(), 7L, "tester"));
        assertEquals(4L, jdbc.queryForObject("SELECT generation FROM host_identity WHERE agent_id='ag_online'", Long.class));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM agent_bound_key WHERE agent_id='ag_online'", Integer.class));
        assertThrows(BusinessException.class, () -> tx.executeWithoutResult(status ->
                bootstrap.consumeForLegacyRegistration(online.token(), online.agentId())));

        seedHost("ag_legacy", 2, false, 0, null);
        var up = tx.execute(status -> bootstrap.createModeSwitch(new ReviewedHost("ag_legacy", 2L),
                "bound", true, 7L, "tester", null));
        assertEquals(2L, jdbc.queryForObject("SELECT generation FROM host_identity WHERE agent_id='ag_legacy'", Long.class));
        assertEquals("bound", up.mode());
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM agent_bound_key WHERE agent_id='ag_legacy'", Integer.class));
        assertTrue(jdbc.queryForObject("SELECT secret_encrypted FROM agent_bootstrap_session WHERE id=?",
                String.class, up.id()).startsWith("v2:"));
    }

    @Test
    void unverifiableArtifactsDoNotChangeTheIdentityOrCreateASwitchSession() {
        seedHost("ag_artifact", 2, true, 1, java.time.LocalDateTime.now());
        when(artifacts.sha256("amd64")).thenThrow(new BusinessException(503, "AGENT_ARTIFACT_UNAVAILABLE"));
        assertThrows(BusinessException.class, () -> tx.execute(status ->
                bootstrap.createModeSwitch(new ReviewedHost("ag_artifact", 2L), "legacy", true, 7L, "tester", null)));
        assertEquals(2L, jdbc.queryForObject("SELECT generation FROM host_identity WHERE agent_id='ag_artifact'", Long.class));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM agent_bound_key WHERE agent_id='ag_artifact'", Integer.class));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM agent_bootstrap_session WHERE agent_id='ag_artifact'", Integer.class));
    }

    @Test
    void configV2AndPerHostOverridesAreCanonicalAndWhitelisted() {
        seedHost("ag_cfg", 1, false, 0, null);
        SystemConfigService systemConfigs = mock(SystemConfigService.class);
        jdbc.update("DELETE FROM system_config WHERE config_key IN ('agent.heartbeat.interval','server.external-url')");
        jdbc.update("INSERT INTO system_config(config_key,config_value) VALUES('agent.heartbeat.interval','045')");
        AgentConfigService config = new AgentConfigService(jdbc, systemConfigs, serverUrls,
                mock(AuditLogService.class), new ObjectMapper());

        var v2 = tx.execute(status -> config.configV2("ag_cfg"));
        assertEquals("legacy", v2.mode());
        assertEquals(v2.hash(), config.hostConfig("ag_cfg").desiredHash());
        assertEquals("45", v2.values().get("agent.heartbeat.interval"));
        assertEquals("info", v2.values().get("agent.log.level"));
        assertEquals(AgentConfigService.hash(v2.values()), v2.hash());
        assertEquals("http://127.0.0.1:18080", v2.serverUrl());
        jdbc.update("INSERT INTO agent_bound_key(agent_id,generation,public_key) VALUES('ag_cfg',1,'fixture'),('ag_cfg',2,'next')");
        assertEquals("bound", config.configV2("ag_cfg").mode());

        var host = new ReviewedHost("ag_cfg", 1L);
        var updated = tx.execute(status -> config.updateHostConfig(host,
                Map.of("heartbeatInterval", 60, "logLevel", "debug"), 7L, "tester"));
        assertEquals(60, updated.desired().get("heartbeatInterval"));
        assertEquals("debug", updated.desired().get("logLevel"));
        assertEquals(AgentConfigService.hash(Map.of("agent.heartbeat.interval", "60", "agent.log.level", "debug")),
                updated.desiredHash());
        assertEquals("60", tx.execute(status -> config.configV2("ag_cfg")).values().get("agent.heartbeat.interval"));

        assertThrows(BusinessException.class, () -> tx.executeWithoutResult(status ->
                config.updateHostConfig(host, Map.of("fileRoot", "/"), 7L, "tester")));
        assertThrows(BusinessException.class, () -> tx.executeWithoutResult(status ->
                config.updateHostConfig(host, Map.of("heartbeatInterval", 0), 7L, "tester")));
        assertThrows(BusinessException.class, () -> AgentConfigService.normalizeEdits(Map.of("heartbeatInterval", 30.5)));
        assertThrows(BusinessException.class, () -> tx.executeWithoutResult(status ->
                config.updateHostConfig(host, Map.of("logLevel", "trace"), 7L, "tester")));

        jdbc.update("UPDATE agent SET runtime_generation=1,runtime_json=? WHERE id='ag_cfg'",
                "{\"heartbeatInterval\":60,\"logLevel\":\"debug\",\"configHash\":\"" + updated.desiredHash() + "\"}");
        var reads = new HostBatchReadCount(jdbc);
        var applied = tx.execute(status -> config.hostConfig("ag_cfg"));
        assertEquals(1, reads.reads());
        assertFalse(applied.pending());
        assertEquals(updated.desiredHash(), applied.appliedHash());
        jdbc.update("UPDATE host_identity SET generation=2 WHERE agent_id='ag_cfg'");
        var replaced = config.hostConfig("ag_cfg");
        assertNull(replaced.appliedHash());
        assertTrue(replaced.applied().isEmpty());
        jdbc.update("UPDATE host_identity SET active=0 WHERE agent_id='ag_cfg'");
        assertEquals(404, assertThrows(BusinessException.class, () -> config.hostConfig("ag_cfg")).getCode());
    }

    private AgentBootstrapService.ManagedTarget seedManagedInstall(String agentId) {
        jdbc.update("INSERT INTO host_credential(id,ip,ssh_port,ssh_username,auth_type,provision_status,target_revision) "
                + "VALUES(71,'192.0.2.10',22,'root','password','SAVED',1)");
        jdbc.update("INSERT INTO host_managed_install(id,credential_id,attempt_id,install_nonce,target_revision,agent_id,arch,"
                        + "host_key_sha256,binary_sha256,config_sha256,unit_sha256,unit_path,inventory_json,lifecycle,revision,created_at,updated_at) "
                        + "VALUES('managed-install',71,'attempt',?,1,?,'amd64',?,?,?,?, '/etc/systemd/system/easyshell-agent.service',"
                        + "'{}','INSTALLED',1,CURRENT_TIMESTAMP(6),CURRENT_TIMESTAMP(6))",
                "a".repeat(64), agentId, "b".repeat(64), "c".repeat(64), "d".repeat(64), "e".repeat(64));
        return new AgentBootstrapService.ManagedTarget("managed-install", 1L, 71L);
    }

    private void seedHost(String agentId, long generation, boolean bound, int status, java.time.LocalDateTime heartbeat) {
        Agent agent = new Agent();
        agent.setId(agentId);
        agent.setHostname(agentId);
        agent.setIp("192.0.2.10");
        agent.setStatus(status);
        agent.setLastHeartbeat(heartbeat);
        agent.setAgentVersion("test");
        agent.setRegisteredAt(java.time.LocalDateTime.now().minusDays(1));
        stored.put(agentId, agent);
        jdbc.update("INSERT INTO agent(id, hostname, ip, status, last_heartbeat, agent_version, registered_at) VALUES(?,?,?,?,?,?,CURRENT_TIMESTAMP(6))",
                agentId, agentId, "192.0.2.10", status,
                heartbeat == null ? null : Timestamp.valueOf(heartbeat), "test");
        jdbc.update("INSERT INTO host_identity(agent_id, generation, active) VALUES(?,?,1)", agentId, generation);
        if (bound) {
            jdbc.update("INSERT INTO agent_bound_key(agent_id, generation, public_key) VALUES(?,?,?)",
                    agentId, generation, "ed25519-test-key");
        }
        jdbc.update("INSERT INTO agent_key_challenge(challenge_hash, agent_id, generation, expires_at) "
                + "VALUES(?,?,?,TIMESTAMPADD(SECOND, 60, CURRENT_TIMESTAMP(6)))", AgentBootstrapService.hash("challenge:" + agentId), agentId, generation);
        jdbc.update("INSERT INTO agent_enrollment_token(token_hash, agent_id, generation, initiated_by, expires_at) "
                + "VALUES(?,?,?,?,TIMESTAMPADD(SECOND, 60, CURRENT_TIMESTAMP(6)))", AgentBootstrapService.hash(agentId), agentId, generation, 7L);
    }

    private void insertLegacySession(String agentId, String token) {
        jdbc.update("INSERT INTO agent_bootstrap_session(id, token_hash, agent_id, mode, operation, generation, "
                        + "server_url, hostname, status, initiated_by, expires_at, created_at) "
                        + "VALUES(?,?,?,'legacy','INSTALL',NULL,?,'retired','WAITING',?,?,?)",
                UUID.randomUUID().toString(), AgentBootstrapService.hash(token), agentId,
                "http://127.0.0.1:18080", 7L,
                Timestamp.from(Instant.now().plusSeconds(1800)), Timestamp.from(Instant.now()));
    }

    private void persist(Agent agent) {
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM agent WHERE id=?", Integer.class, agent.getId());
        if (count == null || count == 0) {
            jdbc.update("INSERT INTO agent(id, hostname, ip, status, agent_version, last_heartbeat, registered_at) "
                            + "VALUES(?,?,?,?,?,?,?)", agent.getId(), agent.getHostname(), agent.getIp(),
                    agent.getStatus(), agent.getAgentVersion(),
                    agent.getLastHeartbeat() == null ? null : Timestamp.valueOf(agent.getLastHeartbeat()),
                    agent.getRegisteredAt() == null ? null : Timestamp.valueOf(agent.getRegisteredAt()));
        } else {
            jdbc.update("UPDATE agent SET hostname=?, ip=?, status=?, agent_version=?, last_heartbeat=? WHERE id=?",
                    agent.getHostname(), agent.getIp(), agent.getStatus(), agent.getAgentVersion(),
                    agent.getLastHeartbeat() == null ? null : Timestamp.valueOf(agent.getLastHeartbeat()), agent.getId());
        }
    }
}
