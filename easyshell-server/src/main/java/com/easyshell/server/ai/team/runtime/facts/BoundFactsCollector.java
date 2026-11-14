package com.easyshell.server.ai.team.runtime.facts;

import com.easyshell.server.ai.team.execution.TeamExecutionTypes.WorkRef;
import com.easyshell.server.ai.team.execution.contract.BoundCapture;
import com.easyshell.server.ai.resource.ResourceScope;

public interface BoundFactsCollector {
    record Request(WorkRef root, long actualUserId, String sourceIp, String bindingResourceAgentId,
                   long currentUserMessageId, ResourceScope preacquiredScope) {}
    /** MANDATORY same-connection capture. Caller owns session/topic locks and atomic send rollback. */
    BoundCapture capture(Request request);
}
