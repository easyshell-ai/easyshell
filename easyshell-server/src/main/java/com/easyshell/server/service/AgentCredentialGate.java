package com.easyshell.server.service;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.security.AgentCredentialContext;
import com.easyshell.server.security.AgentCredentialGenerationValidator;
import java.time.Instant;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Operation-time credential check. Identity lock remains held until the business transaction ends. */
@Service
@RequiredArgsConstructor
public class AgentCredentialGate {
    private final HostIdentityService identities;
    private final AgentCredentialGenerationValidator credentials;
    private final SystemConfigService configs;

    @Transactional(propagation = Propagation.MANDATORY)
    public HostIdentityService.Identity lockCurrent(AgentCredentialContext credential) {
        if (credential == null) throw new BusinessException(401, "Agent credential context required");
        var identity = identities.lockExisting(credential.agentId());
        if (identity == null || !credential.agentId().equals(identity.agentId()) || !identity.active() || identity.generation() <= 0
                || !credential.expiresAt().isAfter(Instant.now())) {
            throw new BusinessException(401, "Agent credential is not current");
        }
        if (credential.kind() == AgentCredentialContext.Kind.BOUND) {
            if (credential.expectedGeneration() != identity.generation()) {
                throw new BusinessException(401, "Agent generation changed");
            }
        } else {
            // Legacy tokens can also carry a generation claim (new issuance); compare it so
            // a token signed before retirement is useless after reactivation.
            if (credential.expectedGeneration() != null
                    && !credential.expectedGeneration().equals(identity.generation())) {
                throw new BusinessException(401, "Agent generation changed");
            }
            if (!credentials.permitsLegacyLocked(credential.agentId())) {
                throw new BusinessException(401, "Legacy agent credential rejected");
            }
        }
        return identity;
    }

    @Transactional
    public Map<String, String> configSnapshot(AgentCredentialContext credential) {
        lockCurrent(credential);
        return Map.copyOf(configs.getAgentConfig());
    }
}
