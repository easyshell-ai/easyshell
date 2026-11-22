package com.easyshell.server.security;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/**
 * Single authority for the installation-level setup token.
 *
 * <p>The token comes from {@code easyshell.setup.token} or the legacy
 * {@code EASYSHELL_SETUP_TOKEN} environment variable. Both the first-run installer and the
 * account-administration guard must read and compare it here, so their behaviour cannot
 * drift apart. The value is never logged, audited, or returned to a caller.</p>
 */
@Component
public class SetupTokenVerifier {

    private final String setupToken;

    public SetupTokenVerifier(
            @Value("${easyshell.setup.token:${EASYSHELL_SETUP_TOKEN:}}") String setupToken) {
        this.setupToken = setupToken == null ? "" : setupToken;
    }

    /** Whether the deployment configured a token at all. */
    public boolean isConfigured() {
        return !setupToken.isBlank();
    }

    /**
     * Constant-time comparison in UTF-8. A missing configured token never matches; callers
     * that need the distinct 503 result must check {@link #isConfigured()} first.
     */
    public boolean matches(String suppliedToken) {
        if (!isConfigured() || suppliedToken == null) {
            return false;
        }
        return MessageDigest.isEqual(setupToken.getBytes(StandardCharsets.UTF_8),
                suppliedToken.getBytes(StandardCharsets.UTF_8));
    }
}
