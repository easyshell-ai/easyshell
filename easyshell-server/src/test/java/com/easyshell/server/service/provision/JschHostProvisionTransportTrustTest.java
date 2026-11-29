package com.easyshell.server.service.provision;

import com.easyshell.server.util.CryptoUtils;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

class JschHostProvisionTransportTrustTest {

    private JdbcTemplate jdbc;
    private JschHostProvisionTransport transport;
    private AttemptContext context;

    @BeforeEach
    void setUp() {
        var dataSource = new DriverManagerDataSource("jdbc:h2:mem:host_trust_" + UUID.randomUUID()
                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1", "sa", "");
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

    @Test
    void firstUsePersistsFingerprintAndMatchingPinIsAccepted() throws Exception {
        byte[] key = "host-key".getBytes(StandardCharsets.UTF_8);
        var first = new PinnedHostKeyRepository(null, null);
        first.check("host:22", key);
        transport.pinHostKey(context, first);
        String stored = jdbc.queryForObject("SELECT host_key_sha256 FROM host_credential WHERE id=7", String.class);
        assertThat(stored).isEqualTo(first.seenSha256());

        var second = new PinnedHostKeyRepository(stored, null);
        second.check("host:22", key);
        transport.pinHostKey(context, second);
        assertThat(jdbc.queryForObject("SELECT host_key_sha256 FROM host_credential WHERE id=7", String.class))
                .isEqualTo(stored);
    }

    @Test
    void changedKeyFailsClosedBeforeWriting() {
        byte[] key = "host-key".getBytes(StandardCharsets.UTF_8);
        var repo = new PinnedHostKeyRepository("0".repeat(64), null);
        assertThatThrownBy(() -> repo.check("host:22", key))
                .isInstanceOf(ProvisionFailure.class)
                .extracting(error -> ((ProvisionFailure) error).code())
                .isEqualTo("SSH_HOST_KEY_CHANGED");
        assertThat(jdbc.queryForObject("SELECT host_key_sha256 FROM host_credential WHERE id=7", String.class)).isNull();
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
