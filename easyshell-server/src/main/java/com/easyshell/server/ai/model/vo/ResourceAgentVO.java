package com.easyshell.server.ai.model.vo;

import com.easyshell.server.ai.resource.ResourceAgentResolution;
import com.easyshell.server.ai.resource.ResourceQualification;
import com.easyshell.server.ai.resource.ResourceType;

/** Public identity view deliberately excludes the scope's actor and source address. */
public record ResourceAgentVO(String id, ResourceType resourceType, String resourceId,
                              long resourceGeneration, String displayName, String templateKey,
                              ResourceQualification qualification) {
    public static ResourceAgentVO from(ResourceAgentResolution resolution) {
        return new ResourceAgentVO(resolution.id(), resolution.resourceType(), resolution.resourceId(),
                resolution.resourceGeneration(), resolution.displayName(), resolution.templateKey(),
                resolution.qualification());
    }
}
