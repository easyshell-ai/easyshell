package com.easyshell.server.service.provision;

import com.jcraft.jsch.HostKey;
import com.jcraft.jsch.HostKeyRepository;
import com.jcraft.jsch.UserInfo;

import java.security.MessageDigest;
import java.util.HexFormat;

/**
 * Per-host TOFU pin with an optional global known_hosts fallback.
 *
 * <p>The check runs during SSH key exchange, before authentication. A missing pin
 * accepts the first key; a present pin must match exactly. When a global
 * known_hosts repository is configured it is authoritative for hosts without a
 * per-host pin. Any mismatch is an explicit failure, never a silent re-TOFU.</p>
 */
final class PinnedHostKeyRepository implements HostKeyRepository {
    private final String expectedSha256;
    private final HostKeyRepository global;
    private volatile String seenSha256;

    PinnedHostKeyRepository(String expectedSha256, HostKeyRepository global) {
        if (expectedSha256 != null && !expectedSha256.isBlank()
                && !expectedSha256.matches("[a-fA-F0-9]{64}")) {
            throw new ProvisionFailure("SSH_HOST_KEY_PIN_INVALID");
        }
        this.expectedSha256 = expectedSha256 == null || expectedSha256.isBlank()
                ? null : expectedSha256.toLowerCase(java.util.Locale.ROOT);
        this.global = global;
    }

    String seenSha256() { return seenSha256; }

    boolean hasPerHostPin() { return expectedSha256 != null; }

    @Override
    public int check(String host, byte[] key) {
        seenSha256 = null;
        String actual = sha256(key);
        if (expectedSha256 != null) {
            if (!expectedSha256.equals(actual)) {
                throw new ProvisionFailure("SSH_HOST_KEY_CHANGED");
            }
        } else if (global != null) {
            int status = global.check(host, key);
            if (status == CHANGED) throw new ProvisionFailure("SSH_HOST_KEY_CHANGED");
            if (status != OK) throw new ProvisionFailure("SSH_HOST_KEY_UNTRUSTED");
        }
        seenSha256 = actual;
        return OK; // first use: TOFU, persisted by the transport after connect
    }

    @Override public void add(HostKey hostkey, UserInfo ui) {
        if (global != null) global.add(hostkey, ui);
    }
    @Override public void remove(String host, String type) {
        if (global != null) global.remove(host, type);
    }
    @Override public void remove(String host, String type, byte[] key) {
        if (global != null) global.remove(host, type, key);
    }
    @Override public String getKnownHostsRepositoryID() {
        return global == null ? "per-host-pin" : global.getKnownHostsRepositoryID();
    }
    @Override public HostKey[] getHostKey() {
        return global == null ? new HostKey[0] : global.getHostKey();
    }
    @Override public HostKey[] getHostKey(String host, String type) {
        return global == null ? new HostKey[0] : global.getHostKey(host, type);
    }

    private static String sha256(byte[] key) {
        if (key == null || key.length == 0) throw new ProvisionFailure("SSH_HOST_KEY_MISSING");
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(key));
        } catch (Exception unavailable) {
            throw new ProvisionFailure("SSH_HOST_KEY_INVALID");
        }
    }
}
