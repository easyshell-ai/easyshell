package com.easyshell.server.hostsecurity.service;

import com.easyshell.server.ai.repository.AiChatSubmissionRepository;
import com.easyshell.server.ai.service.AiChatRuns;
import com.easyshell.server.hostsecurity.entity.HostSecurityScan;
import com.easyshell.server.hostsecurity.model.HostSecurityLaunchState;
import com.easyshell.server.hostsecurity.model.HostSecurityScanStatus;
import com.easyshell.server.hostsecurity.model.HostSecurityScanType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/** The same durable launch facts govern scan projections and user-initiated cancellation. */
record ScanLaunchFacts(HostSecurityLaunchState state, boolean canArchive, boolean canStop, String runId) {
    private static final ScanLaunchFacts UNKNOWN = new ScanLaunchFacts(HostSecurityLaunchState.UNKNOWN, false, false, null);

    boolean canStart() {
        return state == HostSecurityLaunchState.NOT_STARTED;
    }

    static ScanLaunchFacts resolve(HostSecurityScan scan, long evidenceCount, AiChatSubmissionRepository submissions,
                                   AiChatRuns chatRuns, JdbcTemplate jdbc) {
        return resolve(scan, () -> {
            var entry = scan.getScanType() == HostSecurityScanType.MANUAL && submissions != null
                    ? submissions.find(scan.getActorUserId(), digest(scan)).orElse(null) : null;
            boolean busy = evidenceCount > 0;
            if (scan.getAiRunId() == null && !busy) {
                String session = scan.getAiSessionId();
                busy = chatRuns != null && chatRuns.activeRunId(session) != null;
                if (!busy && jdbc != null) {
                    busy = Boolean.TRUE.equals(jdbc.query("SELECT 1 FROM ai_chat_run_snapshot WHERE session_id=? LIMIT 1",
                            (java.sql.ResultSet rs) -> Boolean.valueOf(rs.next()), session));
                }
            }
            return new Pending(entry, busy);
        });
    }

    private record Pending(AiChatSubmissionRepository.Entry entry, boolean busy) {}
    private record Claim(long actor, String digest) {}

    private static String digest(HostSecurityScan scan) {
        return HostSecurityJson.sha256(HostSecurityScanService.manualStartKey(scan.getId()));
    }

    /** A scan page is bounded to 200 rows. A failed lookup cannot grant start or stop. */
    static Map<Long, ScanLaunchFacts> page(List<HostSecurityScan> scans, AiChatRuns runs, JdbcTemplate jdbc) {
        var pending = scans.stream().filter(scan -> scan.getStatus() == HostSecurityScanStatus.PENDING
                && scan.getId() != null && scan.getActorUserId() != null && scan.getAiSessionId() != null).toList();
        Map<Long, Pending> evidence = Map.of();
        if (!pending.isEmpty() && jdbc != null) {
            try {
                evidence = pendingEvidence(pending, runs, new NamedParameterJdbcTemplate(jdbc));
            } catch (org.springframework.dao.DataAccessException unavailable) {
                // Other rows still have authoritative launch states without a pending lookup.
            }
        }
        var facts = new HashMap<Long, ScanLaunchFacts>();
        for (var scan : scans) {
            Pending row = evidence.get(scan.getId());
            facts.put(scan.getId(), resolve(scan, () -> row));
        }
        return facts;
    }

    private static Map<Long, Pending> pendingEvidence(List<HostSecurityScan> scans, AiChatRuns runs,
                                                       NamedParameterJdbcTemplate jdbc) {
        var byId = scans.stream().collect(Collectors.toMap(HostSecurityScan::getId, scan -> scan));
        var manual = scans.stream().filter(scan -> scan.getScanType() == HostSecurityScanType.MANUAL).toList();
        var entries = new HashMap<Claim, AiChatSubmissionRepository.Entry>();
        if (!manual.isEmpty()) {
            jdbc.query("""
                    SELECT user_id,key_digest,state,run_id,session_id FROM ai_chat_submission
                    WHERE user_id IN (:actors) AND key_digest IN (:keys)
                    """, Map.of("actors", manual.stream().map(HostSecurityScan::getActorUserId).distinct().toList(),
                    "keys", manual.stream().map(ScanLaunchFacts::digest).toList()), rs -> {
                entries.put(new Claim(rs.getLong(1), rs.getString(2)),
                        new AiChatSubmissionRepository.Entry(null, rs.getString(3), rs.getString(4), rs.getString(5)));
            });
        }
        var busy = new HashMap<Long, Boolean>();
        jdbc.query("""
                SELECT s.id,s.version,s.ai_session_id,s.actor_user_id,
                       EXISTS(SELECT 1 FROM host_security_observation o WHERE o.scan_id=s.id),
                       EXISTS(SELECT 1 FROM ai_chat_run_snapshot r WHERE r.session_id=s.ai_session_id)
                FROM host_security_scan s WHERE s.id IN (:ids) AND s.status='PENDING'
                """, Map.of("ids", byId.keySet()), rs -> {
            var scan = byId.get(rs.getLong(1));
            if (scan != null && java.util.Objects.equals(scan.getVersion(), rs.getObject(2, Long.class))
                    && scan.getAiSessionId().equals(rs.getString(3)) && scan.getActorUserId() == rs.getLong(4)) {
                busy.put(scan.getId(), rs.getBoolean(5) || rs.getBoolean(6));
            }
        });
        var sessions = scans.stream().map(HostSecurityScan::getAiSessionId).collect(Collectors.toSet());
        var active = runs == null ? java.util.Set.<String>of() : runs.activeSessionIds(sessions);
        var result = new HashMap<Long, Pending>();
        for (var scan : scans) {
            if (!busy.containsKey(scan.getId())) continue;
            var entry = scan.getScanType() == HostSecurityScanType.MANUAL
                    ? entries.get(new Claim(scan.getActorUserId(), digest(scan))) : null;
            result.put(scan.getId(), new Pending(entry, busy.get(scan.getId()) || active.contains(scan.getAiSessionId())));
        }
        return result;
    }

    private static ScanLaunchFacts resolve(HostSecurityScan scan, Supplier<Pending> evidence) {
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
        Pending pending;
        try {
            pending = evidence.get();
        } catch (org.springframework.dao.DataAccessException unavailable) {
            return UNKNOWN;
        }
        if (pending == null) return UNKNOWN;
        var entry = pending.entry();
        if (entry != null && (runId == null || !"ASSOCIATED".equals(entry.state())
                || !runId.equals(entry.runId()) || !session.equals(entry.sessionId()))) {
            return UNKNOWN;
        }
        if (runId != null) return new ScanLaunchFacts(HostSecurityLaunchState.SUBMITTED, true, true, runId);
        if (scan.getStartedAt() != null || scan.getAiTurnId() != null || pending.busy()) return UNKNOWN;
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
