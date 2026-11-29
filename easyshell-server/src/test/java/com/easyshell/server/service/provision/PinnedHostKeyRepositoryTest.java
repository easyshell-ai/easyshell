package com.easyshell.server.service.provision;

import com.jcraft.jsch.HostKey;
import com.jcraft.jsch.HostKeyRepository;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class PinnedHostKeyRepositoryTest {

    private static final byte[] KEY = "ssh-ed25519-host-key".getBytes(StandardCharsets.UTF_8);

    private static String sha(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    @Test
    void firstUseAcceptsAndExposesFingerprintForPersistence() throws Exception {
        var repo = new PinnedHostKeyRepository(null, null);
        assertThat(repo.check("host:22", KEY)).isEqualTo(HostKeyRepository.OK);
        assertThat(repo.seenSha256()).isEqualTo(sha(KEY));
        assertThat(repo.hasPerHostPin()).isFalse();
    }

    @Test
    void matchingPinAccepts() throws Exception {
        var repo = new PinnedHostKeyRepository(sha(KEY), null);
        assertThat(repo.check("host:22", KEY)).isEqualTo(HostKeyRepository.OK);
    }

    @Test
    void changedPinFailsClosedBeforeAuthentication() throws Exception {
        var repo = new PinnedHostKeyRepository("0".repeat(64), null);
        assertThatThrownBy(() -> repo.check("host:22", KEY))
                .isInstanceOf(ProvisionFailure.class)
                .extracting(error -> ((ProvisionFailure) error).code())
                .isEqualTo("SSH_HOST_KEY_CHANGED");
    }

    @Test
    void configuredGlobalKnownHostsIsStrictWhenNoPerHostPinExists() {
        HostKeyRepository global = mock(HostKeyRepository.class);
        when(global.check(any(), any())).thenReturn(HostKeyRepository.NOT_INCLUDED);
        var repo = new PinnedHostKeyRepository(null, global);
        assertThatThrownBy(() -> repo.check("host:22", KEY))
                .isInstanceOf(ProvisionFailure.class)
                .extracting(error -> ((ProvisionFailure) error).code())
                .isEqualTo("SSH_HOST_KEY_UNTRUSTED");

        when(global.check(any(), any())).thenReturn(HostKeyRepository.OK);
        assertThat(new PinnedHostKeyRepository(null, global).check("host:22", KEY))
                .isEqualTo(HostKeyRepository.OK);
    }

    @Test
    void malformedStoredPinIsRejected() {
        assertThatThrownBy(() -> new PinnedHostKeyRepository("not-a-sha256", null))
                .isInstanceOf(ProvisionFailure.class)
                .extracting(error -> ((ProvisionFailure) error).code())
                .isEqualTo("SSH_HOST_KEY_PIN_INVALID");
    }

    @Test
    void delegatesHostKeyListingToGlobalRepository() {
        HostKeyRepository global = mock(HostKeyRepository.class);
        HostKey[] keys = new HostKey[0];
        when(global.getHostKey()).thenReturn(keys);
        when(global.getHostKey("host", "ssh-ed25519")).thenReturn(keys);
        when(global.getKnownHostsRepositoryID()).thenReturn("global");
        var repo = new PinnedHostKeyRepository(null, global);
        assertThat(repo.getHostKey()).isSameAs(keys);
        assertThat(repo.getHostKey("host", "ssh-ed25519")).isSameAs(keys);
        assertThat(repo.getKnownHostsRepositoryID()).isEqualTo("global");
    }
}
