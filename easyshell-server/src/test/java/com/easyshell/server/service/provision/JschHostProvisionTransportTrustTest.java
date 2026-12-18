package com.easyshell.server.service.provision;

import com.easyshell.server.util.CryptoUtils;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jcraft.jsch.HostKeyRepository;
import com.jcraft.jsch.JSchChangedHostKeyException;
import com.jcraft.jsch.JSchException;
import com.jcraft.jsch.JSchRevokedHostKeyException;
import com.jcraft.jsch.JSchUnknownHostKeyException;
import com.jcraft.jsch.Session;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.anyInt;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class JschHostProvisionTransportTrustTest {

    private static final byte[] KEY = "host-key".getBytes(StandardCharsets.UTF_8);
    private SingleConnectionDataSource dataSource;
    private JdbcTemplate jdbc;
    private JschHostProvisionTransport transport;
    private AttemptContext context;

    @BeforeEach
    void setUp() {
        dataSource = new SingleConnectionDataSource("jdbc:h2:mem:host_trust_" + UUID.randomUUID()
                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE", "sa", "", true);
        jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("CREATE TABLE host_credential(id BIGINT PRIMARY KEY,host_key_sha256 VARCHAR(64))");
        jdbc.execute("CREATE TABLE host_managed_install(id VARCHAR(36) PRIMARY KEY,credential_id BIGINT,"
                + "host_key_sha256 VARCHAR(64),created_at TIMESTAMP(6))");
        jdbc.update("INSERT INTO host_credential VALUES(7,NULL)");
        var settings = new HostProvisionSettings.Snapshot("https://example.test", "bootstrap", "",
                "unused", "", "", "", "test", "go1.26.0", new byte[0]);
        context = new AttemptContext("attempt", "claim", "INSTALL", 7, 1, "192.0.2.1", 22,
                "root", "password", "encrypted", "1", Instant.now().plusSeconds(300), settings,
                stage -> { }, change -> { });
        transport = new JschHostProvisionTransport(mock(CryptoUtils.class), mock(HostAgentArtifacts.class),
                mock(HostProvisionSettings.class), jdbc, new ObjectMapper());
    }

    @AfterEach
    void tearDown() {
        dataSource.destroy();
    }

    private Session handshake(PinnedHostKeyRepository repo, JSchException failure) throws JSchException {
        Session session = mock(Session.class);
        doAnswer(call -> {
            repo.check("host:22", KEY);
            if (failure != null) throw failure;
            return null;
        }).when(session).connect(anyInt());
        return session;
    }

    @Test
    void firstUsePersistsFingerprintAndMatchingPinIsAccepted() throws Exception {
        var first = new PinnedHostKeyRepository(null, null);
        var session = handshake(first, null);
        String accepted = transport.connectAndPin(session, 700, context, first);
        var order = inOrder(session);
        order.verify(session).setHostKeyRepository(first);
        order.verify(session).setConfig("StrictHostKeyChecking", "yes");
        order.verify(session).connect(700);
        String stored = jdbc.queryForObject("SELECT host_key_sha256 FROM host_credential WHERE id=7", String.class);
        assertThat(stored).isNotNull().isEqualTo(first.seenSha256()).isEqualTo(accepted);

        var second = new PinnedHostKeyRepository(stored, null);
        transport.connectAndPin(handshake(second, null), 700, context, second);
        assertThat(jdbc.queryForObject("SELECT host_key_sha256 FROM host_credential WHERE id=7", String.class))
                .isEqualTo(stored);
    }

    @Test
    void repositoryRejectionsArePreservedWithoutPublishingRejectedFingerprints() throws Exception {
        var changed = new PinnedHostKeyRepository("0".repeat(64), null);
        assertRejection(changed, null, "SSH_HOST_KEY_CHANGED");
        assertThat(changed.seenSha256()).isNull();

        var global = mock(HostKeyRepository.class);
        when(global.check("host:22", KEY)).thenReturn(HostKeyRepository.NOT_INCLUDED, HostKeyRepository.CHANGED);
        assertRejection(new PinnedHostKeyRepository(null, global), null, "SSH_HOST_KEY_UNTRUSTED");
        assertRejection(new PinnedHostKeyRepository(null, global), null, "SSH_HOST_KEY_CHANGED");
    }

    @Test
    void typedHandshakeRejectionsOverrideProseAndPreventFirstUsePinning() throws Exception {
        var changed = mock(JSchChangedHostKeyException.class);
        when(changed.getMessage()).thenReturn("unbekannt");
        assertRejection(new PinnedHostKeyRepository(null, null), changed, "SSH_HOST_KEY_CHANGED");
        var unknown = mock(JSchUnknownHostKeyException.class);
        when(unknown.getMessage()).thenReturn("HostKey changed");
        assertRejection(new PinnedHostKeyRepository(null, null), unknown, "SSH_HOST_KEY_UNTRUSTED");
        assertRejection(new PinnedHostKeyRepository(null, null), mock(JSchRevokedHostKeyException.class),
                "SSH_HOST_KEY_UNTRUSTED");
    }

    private void assertRejection(PinnedHostKeyRepository repo, JSchException failure, String expected) throws Exception {
        var session = handshake(repo, failure);
        assertThatThrownBy(() -> transport.connectAndPin(session, 700, context, repo))
                .isInstanceOfSatisfying(ProvisionFailure.class, error -> assertThat(error.code()).isEqualTo(expected));
        verify(session).connect(anyInt());
        assertThat(transport.storedHostKey(7)).isNull();
    }

    @Test
    void genericHandshakeFailureAfterKeyCheckCannotImplyMismatchOrPinTheKey() throws Exception {
        var repo = new PinnedHostKeyRepository(null, null);
        var failure = new JSchException("reject HostKey: changed");
        var session = handshake(repo, failure);
        assertThatThrownBy(() -> transport.connectAndPin(session, 700, context, repo)).isSameAs(failure);
        assertThat(ProvisionFailure.classify(failure)).isEqualTo("SSH_PROTOCOL_OR_AUTH_FAILED");
        verify(session).connect(anyInt());
        assertThat(transport.storedHostKey(7)).isNull();
    }

    @Test
    void missingRepositoryCheckOrConcurrentDifferentPinFailsClosed() throws Exception {
        var repo = new PinnedHostKeyRepository(null, null);
        assertThatThrownBy(() -> transport.connectAndPin(mock(Session.class), 700, context, repo))
                .isInstanceOfSatisfying(ProvisionFailure.class,
                        error -> assertThat(error.code()).isEqualTo("SSH_HOST_KEY_MISSING"));
        assertThat(jdbc.queryForObject("SELECT host_key_sha256 FROM host_credential WHERE id=7", String.class)).isNull();

        String concurrent = "b".repeat(64);
        jdbc.update("UPDATE host_credential SET host_key_sha256=? WHERE id=7", concurrent);
        var session = handshake(repo, null);
        assertThatThrownBy(() -> transport.connectAndPin(session, 700, context, repo))
                .isInstanceOfSatisfying(ProvisionFailure.class,
                        error -> assertThat(error.code()).isEqualTo("SSH_HOST_KEY_CHANGED"));
        assertThat(transport.storedHostKey(7)).isEqualTo(concurrent);
    }

    @Test
    void managedInstallKeyBackfillsCredentialAndIsUsedAsPin() throws Exception {
        String known = "a".repeat(64);
        jdbc.update("INSERT INTO host_managed_install VALUES('install',7,?,CURRENT_TIMESTAMP(6))", known);
        assertThat(transport.storedHostKey(7)).isEqualTo(known);

        byte[] key = "host-key".getBytes(StandardCharsets.UTF_8);
        var repo = new PinnedHostKeyRepository(known, null);
        assertThatThrownBy(() -> repo.check("host:22", key)).isInstanceOf(ProvisionFailure.class);
    }
}
