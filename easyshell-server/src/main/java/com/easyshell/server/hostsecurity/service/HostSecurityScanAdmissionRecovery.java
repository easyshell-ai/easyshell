package com.easyshell.server.hostsecurity.service;

import com.easyshell.server.ai.context.SessionMutationLease;
import com.easyshell.server.ai.repository.AiScheduledTaskRepository;
import com.easyshell.server.ai.service.AiScheduleOccurrenceService;
import com.easyshell.server.ai.service.ChatLaunch;
import com.easyshell.server.hostsecurity.model.HostSecurityScanStatus;
import com.easyshell.server.hostsecurity.model.HostSecurityScanType;
import com.easyshell.server.hostsecurity.repository.HostSecurityScanRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.availability.ApplicationAvailability;
import org.springframework.boot.availability.ReadinessState;
import org.springframework.boot.context.event.ApplicationStartedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/** Retire interrupted scheduled admissions without resubmitting their occurrence or chat. */
@Slf4j
@Service
public class HostSecurityScanAdmissionRecovery {
    private static final int PAGE_SIZE = 32;
    private static final String INTERRUPTED = "SECURITY_SCAN_ADMISSION_INTERRUPTED";
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final ApplicationAvailability availability;
    private final SessionMutationLease leases;
    private final AiScheduledTaskRepository schedules;
    private final HostSecurityScanRepository scans;
    private final HostSecurityScanService lifecycle;
    private final AiScheduleOccurrenceService occurrences;
    private long startupMaxId = -1;
    private long after;

    public HostSecurityScanAdmissionRecovery(JdbcTemplate jdbc, PlatformTransactionManager manager,
                                              ApplicationAvailability availability, SessionMutationLease leases,
                                              AiScheduledTaskRepository schedules, HostSecurityScanRepository scans,
                                              HostSecurityScanService lifecycle, AiScheduleOccurrenceService occurrences) {
        this.jdbc = jdbc;
        this.transactions = new TransactionTemplate(manager);
        this.transactions.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.transactions.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.availability = availability;
        this.leases = leases;
        this.schedules = schedules;
        this.scans = scans;
        this.lifecycle = lifecycle;
        this.occurrences = occurrences;
    }

    /** Before HostAclMigrationRunner registers security timers. Never advance this boundary on a live server. */
    @EventListener(ApplicationStartedEvent.class)
    public synchronized void captureAdmissions() {
        if (startupMaxId < 0) {
            startupMaxId = jdbc.queryForObject("SELECT COALESCE(MAX(id),0) FROM host_security_scan", Long.class);
        }
    }

    private record Candidate(long id, long schedule, String occurrence, String session, long actor,
                             ChatLaunch.Schedule expected) {}

    /** A start exception can follow a successful commit. Retire only a provably untouched admission. */
    public boolean retireUnstarted(ChatLaunch.Investigation start) {
        var schedule = start.schedule();
        var candidate = new Candidate(start.scanId(), schedule.taskId(), schedule.occurrenceId(),
                start.sessionId(), start.actorId(), schedule);
        return retire(candidate, "AI_RUN_START_FAILED");
    }

    private boolean retire(Candidate candidate, String reason) {
        try (var ignored = leases.acquire(candidate.session())) {
            return Boolean.TRUE.equals(transactions.execute(tx -> recover(candidate, reason)));
        } catch (RuntimeException failure) {
            log.warn("Security admission recovery skipped scan={} class={}",
                    candidate.id(), failure.getClass().getSimpleName());
            return false;
        }
    }

    @Scheduled(fixedDelay = 5000)
    public synchronized void recoverBatch() {
        if (after >= startupMaxId || availability.getReadinessState() != ReadinessState.ACCEPTING_TRAFFIC) return;
        var page = jdbc.query("""
                SELECT id,scheduled_task_id,occurrence_id,ai_session_id,actor_user_id FROM host_security_scan
                WHERE id>? AND id<=? AND scan_type='SCHEDULED' AND status='PENDING'
                  AND scheduled_task_id IS NOT NULL AND occurrence_id IS NOT NULL
                  AND ai_run_id IS NULL AND ai_turn_id IS NULL AND started_at IS NULL
                ORDER BY id LIMIT ?
                """, (rs, n) -> new Candidate(rs.getLong(1), rs.getLong(2), rs.getString(3), rs.getString(4), rs.getLong(5), null),
                after, startupMaxId, PAGE_SIZE);
        for (var candidate : page) {
            retire(candidate, INTERRUPTED);
            after = candidate.id();
        }
        if (page.size() < PAGE_SIZE) after = startupMaxId;
    }

    private boolean recover(Candidate candidate, String reason) {
        // Match admission's definition lock, then bindInitialRun's scan lock. A late callback
        // must still find PENDING under this same lock before AiChatRuns can subscribe.
        var task = schedules.lockById(candidate.schedule()).orElse(null);
        if (task == null || !task.isSecurityScan()) return false;
        var scan = scans.lockById(candidate.id()).orElse(null);
        if (scan == null || scan.getScanType() != HostSecurityScanType.SCHEDULED
                || scan.getStatus() != HostSecurityScanStatus.PENDING || scan.getVersion() != 0
                || scan.getFirstAiRunId() != null || scan.getFirstAiTurnId() != null
                || scan.getAiRunId() != null || scan.getAiTurnId() != null || scan.getAiSummary() != null
                || scan.getStartedAt() != null || scan.getFinishedAt() != null || !"NOT_STARTED".equals(scan.getCoverage())
                || !task.getId().equals(scan.getScheduledTaskId())
                || !("scheduled_task:" + task.getId()).equals(scan.getActiveScheduleKey())
                || !candidate.session().equals(scan.getActiveSessionId())
                || !candidate.session().equals(scan.getAiSessionId())
                || !candidate.occurrence().equals(scan.getOccurrenceId())
                || candidate.actor() != scan.getActorUserId()
                || scans.lockOwnedSession(candidate.session(), candidate.actor()).filter(candidate.session()::equals).isEmpty()
                || !untouched(scan.getId())) return false;

        var claim = occurrences.lockScanClaim(scan.getOccurrenceId(), task.getId(), scan.getId());
        if (claim == null || claim.actor() != candidate.actor()
                || candidate.expected() != null && !candidate.expected().equals(claim.schedule())
                || !claim.definition().equals(scan.getDefinitionSnapshotJson())
                || !HostSecurityJson.sha256(claim.slotKey()).equals(scan.getSubmissionKeyDigest())) return false;

        var closed = lifecycle.closeScheduled(scan.getId(), HostSecurityScanStatus.FAILED, reason, "scheduler-recovery");
        // The generic terminal projection supplies a start time even for a pre-run failure.
        closed.setStartedAt(null);
        // Do not release either reservation on a lost projection.
        if (closed.getStatus() != HostSecurityScanStatus.FAILED || jdbc.queryForList("""
                SELECT id FROM ai_schedule_occurrence WHERE id=? AND scan_id=? AND state='FAILED' AND run_id IS NULL
                """, String.class, scan.getOccurrenceId(), scan.getId()).isEmpty()) {
            throw new IllegalStateException("Security admission close was not projected");
        }
        return true;
    }

    private boolean untouched(long scanId) {
        // Even an INTERRUPTED snapshot or a historical attempt makes the admission ineligible.
        return !jdbc.queryForList("""
                SELECT c.id FROM host_security_scan s
                JOIN ai_chat_session c ON c.id=s.ai_session_id AND c.user_id=s.actor_user_id
                WHERE s.id=? AND c.message_count=0 AND c.archived_at IS NULL AND c.parent_session_id IS NULL
                  AND c.resource_agent_id IS NULL AND c.workspace_cluster_id IS NULL AND c.review_incident_ref IS NULL
                  AND NOT EXISTS (SELECT 1 FROM ai_ops_start WHERE session_id=c.id)
                  AND NOT EXISTS (SELECT 1 FROM ai_ops_incident WHERE session_id=c.id)
                  AND NOT EXISTS (SELECT 1 FROM host_security_scan h WHERE h.ai_session_id=c.id AND h.id<>s.id)
                  AND NOT EXISTS (SELECT 1 FROM ai_chat_run_snapshot WHERE session_id=c.id)
                  AND NOT EXISTS (SELECT 1 FROM ai_chat_run_attempt WHERE session_id=c.id)
                  AND NOT EXISTS (SELECT 1 FROM ai_chat_turn WHERE session_id=c.id)
                  AND NOT EXISTS (SELECT 1 FROM ai_chat_continuation WHERE session_id=c.id)
                  AND NOT EXISTS (SELECT 1 FROM ai_chat_question WHERE session_id=c.id)
                  AND NOT EXISTS (SELECT 1 FROM ai_chat_message WHERE session_id=c.id)
                  AND NOT EXISTS (SELECT 1 FROM ai_chat_queued_message WHERE session_id=c.id)
                  AND NOT EXISTS (SELECT 1 FROM ai_chat_submission WHERE user_id=c.user_id
                      AND (session_id=c.id OR key_digest=s.submission_key_digest))
                  AND NOT EXISTS (SELECT 1 FROM ai_chat_actual_usage WHERE session_id=c.id)
                  AND NOT EXISTS (SELECT 1 FROM host_security_dispatch_evidence WHERE scan_id=s.id)
                  AND NOT EXISTS (SELECT 1 FROM host_security_observation WHERE scan_id=s.id)
                  AND NOT EXISTS (SELECT 1 FROM host_security_edit WHERE scan_id=s.id)
                  AND EXISTS (SELECT 1 FROM host_security_scan_target WHERE scan_id=s.id)
                  AND NOT EXISTS (SELECT 1 FROM host_security_scan_target WHERE scan_id=s.id
                      AND (state<>'PENDING' OR last_task_id IS NOT NULL OR last_seen_at IS NOT NULL))
                FOR UPDATE
                """, String.class, scanId).isEmpty();
    }
}
