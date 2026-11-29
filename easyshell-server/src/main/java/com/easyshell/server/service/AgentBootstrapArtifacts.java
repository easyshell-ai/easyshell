package com.easyshell.server.service;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.service.provision.HostAgentArtifacts;
import com.easyshell.server.service.provision.HostProvisionSettings;
import org.springframework.stereotype.Service;

/** Loads validated Agent binaries from the provision artifact volume for manual installs. */
@Service
public class AgentBootstrapArtifacts {

    private final HostProvisionSettings settings;
    private final HostAgentArtifacts artifacts;

    public AgentBootstrapArtifacts(HostProvisionSettings settings, HostAgentArtifacts artifacts) {
        this.settings = settings;
        this.artifacts = artifacts;
    }

    public HostAgentArtifacts.Binary load(String arch) {
        if (!"amd64".equals(arch) && !"arm64".equals(arch)) {
            throw new BusinessException(400, "UNSUPPORTED_ARCHITECTURE");
        }
        try {
            return artifacts.load(settings.artifactsSnapshot(), arch);
        } catch (Exception unavailable) {
            throw new BusinessException(503,
                    "AGENT_ARTIFACT_UNAVAILABLE: the configured Agent binary manifest could not be verified");
        }
    }

    public String sha256(String arch) {
        return load(arch).sha256();
    }
}
