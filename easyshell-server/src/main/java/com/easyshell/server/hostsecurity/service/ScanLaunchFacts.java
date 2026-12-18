package com.easyshell.server.hostsecurity.service;

import com.easyshell.server.ai.repository.AiChatSubmissionRepository;
import com.easyshell.server.ai.service.AiChatRuns;
import com.easyshell.server.hostsecurity.entity.HostSecurityScan;
import com.easyshell.server.hostsecurity.model.HostSecurityLaunchState;
import com.easyshell.server.hostsecurity.model.HostSecurityScanStatus;
import com.easyshell.server.hostsecurity.model.HostSecurityScanType;
import org.springframework.jdbc.core.JdbcTemplate;

/** The same durable launch facts govern scan projections and user-initiated cancellation. */
record ScanLaunchFacts(HostSecurityLaunchState state, boolean canArchive, boolean canStop, String runId) {
    private static final ScanLaunchFacts UNKNOWN = new ScanLaunchFacts(HostSecurityLaunchState.UNKNOWN, false, false, null);

    boolean canStart() {
        return state == HostSecurityLaunchState.NOT_STARTED;
    }

    static ScanLaunchFacts resolve(HostSecurityScan scan, long evidenceCount, AiChatSubmissionRepository submissions,
                                   AiChatRuns chatRuns, JdbcTemplate jdbc) {
        String runId = scan.getAiRunId();
        HostSecurityScanStatus status = scan.getStatus();
        if (status != null && status.terminal()) {
            return new ScanLaunchFacts(HostSecurityLaunchState.STARTED, false, false,
                    runId == null || runId.isBlank() ? null : runId.trim());
        }
        String session = scan.getAiSessionId();
        if (status == null || scan.getScanType() == null || scan.getId() == null
                || scan.getActorUserId() == null || scan.getFinishedAt() != null
                || session == null || session.isBlank() || !session.equals(scan.getActiveSessionId())
                || runId != null && (runId.isBlank() || !runId.equals(runId.trim()))) {
            return UNKNOWN;
        }
        if (status == HostSecurityScanStatus.RUNNING || status == HostSecurityScanStatus.WAITING) {
            // A resumed turn may have advanced past the initial submission's run.
            return runId == null ? UNKNOWN : new ScanLaunchFacts(HostSecurityLaunchState.STARTED, false, true, runId);
        }
        // A pending row cannot own a previous launch. A ledger claim alone cannot identify a run.
        if (scan.getFirstAiRunId() != null || scan.getFirstAiTurnId() != null) return UNKNOWN;
        if (scan.getScanType() == HostSecurityScanType.MANUAL && submissions != null) {
            String keyDigest = HostSecurityJson.sha256(HostSecurityScanService.manualStartKey(scan.getId()));
            var entry = submissions.find(scan.getActorUserId(), keyDigest).orElse(null);
            if (entry != null && (runId == null || !"ASSOCIATED".equals(entry.state())
                    || !runId.equals(entry.runId()) || !session.equals(entry.sessionId()))) {
                return UNKNOWN;
            }
        }
        if (runId != null) return new ScanLaunchFacts(HostSecurityLaunchState.SUBMITTED, true, true, runId);
        if (scan.getStartedAt() != null || scan.getAiTurnId() != null || evidenceCount > 0
                || chatRuns != null && chatRuns.activeRunId(session) != null) {
            return UNKNOWN;
        }
        if (jdbc != null) {
            try {
                Boolean hasSessionWork = jdbc.query(
                        "SELECT 1 FROM ai_chat_run_snapshot WHERE session_id=? LIMIT 1",
                        (java.sql.ResultSet rs) -> Boolean.valueOf(rs.next()), session);
                if (Boolean.TRUE.equals(hasSessionWork)) return UNKNOWN;
            } catch (RuntimeException unavailable) {
                return UNKNOWN;
            }
        }
        // A scheduler-owned reservation is never a manual start or stop. It may still be
        // archived before chat registration if there is no evidence of a submitted run.
        if (scan.getScanType() == HostSecurityScanType.SCHEDULED) {
            boolean reserved = scan.getScheduledTaskId() != null && scan.getOccurrenceId() != null
                    && scan.getActiveScheduleKey() != null;
            return new ScanLaunchFacts(HostSecurityLaunchState.UNKNOWN, reserved, false, null);
        }
        return new ScanLaunchFacts(HostSecurityLaunchState.NOT_STARTED, true, false, null);
    }
}
