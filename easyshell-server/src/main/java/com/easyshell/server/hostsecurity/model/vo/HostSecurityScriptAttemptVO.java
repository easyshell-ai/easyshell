package com.easyshell.server.hostsecurity.model.vo;

import com.easyshell.server.hostsecurity.entity.HostSecurityScriptAttempt;
import com.easyshell.server.hostsecurity.model.HostSecurityScriptApplyState;
import com.easyshell.server.hostsecurity.model.HostSecurityScriptExecutionState;

import java.time.LocalDateTime;

/** Minimal attempt evidence: references only, never the full script or task log. */
public record HostSecurityScriptAttemptVO(
        Long id,
        Long findingId,
        Long findingRevision,
        Long scriptVersionId,
        String scriptSha256,
        String agentId,
        Long generation,
        String taskId,
        String jobId,
        String confirmationId,
        HostSecurityScriptExecutionState executionState,
        Integer resultCode,
        String resultSummary,
        LocalDateTime receivedAt,
        LocalDateTime appliedAt,
        HostSecurityScriptApplyState applyState,
        LocalDateTime createdAt) {

    public static HostSecurityScriptAttemptVO from(HostSecurityScriptAttempt attempt) {
        return new HostSecurityScriptAttemptVO(attempt.getId(), attempt.getFindingId(),
                attempt.getFindingRevision(), attempt.getScriptVersionId(), attempt.getScriptSha256(),
                attempt.getAgentId(), attempt.getGeneration(), attempt.getTaskId(), attempt.getJobId(),
                attempt.getConfirmationId(), attempt.getExecutionState(), attempt.getResultCode(),
                attempt.getResultSummary(), attempt.getReceivedAt(), attempt.getAppliedAt(),
                attempt.getApplyState(), attempt.getCreatedAt());
    }
}
