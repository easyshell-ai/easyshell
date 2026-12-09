package com.easyshell.server.service.classification;

import java.util.Map;

/** The sole write boundary for rule membership exceptions. */
public interface RuleMembership {
    void pin(long clusterId, long actorId, String agentId, long expectedGeneration, Map<String, Object> fieldValues);

    void unpin(long clusterId, long actorId, String agentId, long expectedGeneration);
}
