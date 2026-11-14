package com.easyshell.server.ai.team.execution.contract;

import com.easyshell.server.ai.team.service.TeamAdmissionContext;

/**
 * Required bound adapter, MANDATORY same connection. Root has not been inserted yet.
 * Caller already holds session/topic/resource locks before backlog/root admission. No remote I/O.
 * Adapter collects/filters once and validates facts/capability digests through the shared codec.
 */
public interface InitialStateCapture {
    InitialState captureInitialState(AdmissionSource source, TeamAdmissionContext context);
}
