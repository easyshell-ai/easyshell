package com.easyshell.server.service;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.repository.AgentRepository;
import com.easyshell.server.service.provision.HostProvisionAttempts;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/** Blocking uninstall for a proven managed SSH installation, followed by host retirement. */
@Service
@RequiredArgsConstructor
public class HostUninstallService {
    private static final long UNINSTALL_TIMEOUT_MS = 240_000;

    private final AgentRepository agents;
    private final HostProvisionAttempts attempts;
    private final HostLifecycleService lifecycle;

    public record Info(boolean managed, String command) {
    }

    public Info info(String agentId) {
        requireAgent(agentId);
        if (attempts.managedCredentialForAgent(agentId) != null) return new Info(true, null);
        return new Info(false, HostUninstallCommand.render(agentId));
    }

    /**
     * Runs the managed uninstall to a terminal result before deleting the platform record.
     * The remote Agent is never touched when the credential/install proof is absent.
     */
    public void uninstallAndDelete(String agentId, long actorId, String actorName, boolean force) {
        requireAgent(agentId);
        Long credentialId = attempts.managedCredentialForAgent(agentId);
        if (credentialId == null) throw new BusinessException(409, "UNINSTALL_NOT_MANAGED");
        if (!force && lifecycle.activeJobs(agentId) > 0) throw new BusinessException(409, "ACTIVE_TASKS");

        var confirmation = attempts.prepareConfirmation(credentialId, "UNINSTALL");
        String attemptId = attempts.consumeConfirmation(credentialId, confirmation.id());
        String status = attempts.awaitTerminal(attemptId, UNINSTALL_TIMEOUT_MS);
        if (!"UNINSTALLED".equals(status)) {
            throw new BusinessException(409, "UNINSTALL_FAILED");
        }
        // removeHost archives the retained connection record and retires the Agent identity.
        lifecycle.removeHost(agentId, actorId, actorName, force);
    }

    private void requireAgent(String agentId) {
        if (agentId == null || agentId.isBlank() || agents.findById(agentId).isEmpty()) {
            throw new BusinessException(404, "Agent not found: " + agentId);
        }
    }
}
