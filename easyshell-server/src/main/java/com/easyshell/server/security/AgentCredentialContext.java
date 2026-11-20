package com.easyshell.server.security;

import com.easyshell.server.common.exception.BusinessException;
import java.time.Instant;
import org.springframework.security.core.Authentication;

/** Server-created authentication details, never populated from an HTTP payload. */
public record AgentCredentialContext(String agentId, Kind kind, Long expectedGeneration, Instant expiresAt) {
    public enum Kind { BOUND, LEGACY }

    public AgentCredentialContext {
        if (agentId == null || agentId.isBlank() || agentId.length() > 64 || kind == null || expiresAt == null
                || (kind == Kind.BOUND && (expectedGeneration == null || expectedGeneration <= 0))
                || (expectedGeneration != null && expectedGeneration <= 0)) {
            throw new IllegalArgumentException("Invalid agent credential context");
        }
    }

    public static AgentCredentialContext require(Authentication authentication) {
        if (authentication == null || !authentication.isAuthenticated()
                || !(authentication.getPrincipal() instanceof String principal)
                || authentication.getAuthorities().stream().noneMatch(a -> "ROLE_AGENT".equals(a.getAuthority()))
                || !(authentication.getDetails() instanceof AgentCredentialContext credential)
                || !principal.equals(credential.agentId())) {
            throw new BusinessException(401, "Agent credential context required");
        }
        return credential;
    }
}
