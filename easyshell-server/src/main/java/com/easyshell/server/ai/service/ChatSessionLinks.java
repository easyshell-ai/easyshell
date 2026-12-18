package com.easyshell.server.ai.service;

import com.easyshell.server.ai.ops.OpsStartOrigin;
import com.easyshell.server.ai.security.ChatAdmissionRejection;
import com.easyshell.server.hostsecurity.model.FindingScriptRef;
import com.easyshell.server.hostsecurity.model.HostSecurityScanType;
import com.easyshell.server.hostsecurity.model.HostSecurityScriptKind;
import com.easyshell.server.hostsecurity.model.InvestigationRef;
import com.fasterxml.jackson.annotation.JsonInclude;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Objects;

/** Persisted business references, not an authorization or a classification of the user's input. */
public record ChatSessionLinks(Operations operations, String reviewRef, boolean investigation,
                               @JsonInclude(JsonInclude.Include.NON_NULL) InvestigationRef scan,
                               @JsonInclude(JsonInclude.Include.NON_NULL) FindingScriptRef generation) {
    public record Operations(long planId, Long planVersion, long actorId, Long incidentId, String firstRunId,
                             OpsStartOrigin origin) {}
    public static final ChatSessionLinks NONE = new ChatSessionLinks(null, null, false);

    /** Older payloads and reservations can protect a transcript without identifying a writable scan. */
    public ChatSessionLinks(Operations operations, String reviewRef, boolean investigation) {
        this(operations, reviewRef, investigation, null, null);
    }

    public ChatSessionLinks(Operations operations, String reviewRef, boolean investigation, InvestigationRef scan) {
        this(operations, reviewRef, investigation, scan, null);
    }

    public ChatSessionLinks {
        if (scan != null && !investigation || investigation && (operations != null || reviewRef != null)
                || generation != null && (investigation || operations != null || reviewRef != null)) {
            throw conflict();
        }
    }

    public static ChatSessionLinks forScan(InvestigationRef scan) {
        return new ChatSessionLinks(null, null, true, Objects.requireNonNull(scan), null);
    }

    public static ChatSessionLinks forGeneration(FindingScriptRef ref) {
        return new ChatSessionLinks(null, null, false, null, Objects.requireNonNull(ref));
    }

    /** Nonlocking predicate for a session aliased as s. Includes settled and reserved investigations. */
    public static final String UNMANAGED = """
              AND s.review_incident_ref IS NULL
              AND NOT EXISTS (SELECT 1 FROM ai_ops_start o WHERE o.session_id=s.id)
              AND NOT EXISTS (SELECT 1 FROM ai_ops_incident i WHERE i.session_id=s.id)
              AND NOT EXISTS (SELECT 1 FROM host_security_scan h WHERE h.ai_session_id=s.id OR h.active_session_id=s.id)
              AND NOT EXISTS (SELECT 1 FROM ai_chat_scan_action d WHERE d.investigation_session_id=s.id)
              AND NOT EXISTS (SELECT 1 FROM host_security_script_generation g WHERE g.session_id=s.id)
            """;

    public boolean configuration() {
        return operations != null && operations.incidentId() == null;
    }

    public String incidentRef() {
        return operations != null && operations.incidentId() != null ? "ops:" + operations.incidentId() : reviewRef;
    }

    /** Nonlocking even when called under the session lock. A detached incident still owns its transcript. */
    public static ChatSessionLinks read(JdbcTemplate jdbc, String sessionId) {
        if (sessionId == null || sessionId.isBlank()) return NONE;
        var rows = jdbc.query("""
                SELECT s.id,s.user_id,s.review_incident_ref,a.session_id AS started,a.plan_id,a.plan_version,
                       a.actor_id,a.incident_id,a.run_id,a.trigger_kind,a.requested_by,a.wake_version,
                       i.id AS linked_incident,i.session_id AS linked_session,i.plan_id AS linked_plan,i.actor_id AS linked_actor,
                       h.id AS scan_id,h.scan_type,h.actor_user_id,h.ai_session_id,h.active_session_id,
                       h.scheduled_task_id,h.occurrence_id,slot.id AS slot_id,
                       d.investigation_session_id AS reserved,d.actor_id AS reserved_by,d.scan_id AS reserved_scan,
                       b.investigation_session_id AS bound_session,
                       g.session_id AS generation_session,g.actor_id AS generation_actor,g.finding_id,g.agent_id,
                       g.generation,g.kind,g.first_run_id,s.parent_session_id,s.resource_agent_id,s.workspace_cluster_id
                FROM ai_chat_session s
                LEFT JOIN ai_ops_start a ON a.session_id=s.id
                LEFT JOIN ai_ops_incident i ON i.session_id=s.id
                LEFT JOIN host_security_scan h ON h.ai_session_id=s.id
                LEFT JOIN host_security_scan slot ON slot.active_session_id=s.id
                LEFT JOIN ai_chat_scan_action d ON d.investigation_session_id=s.id
                LEFT JOIN ai_chat_scan_action b ON b.scan_id=h.id
                LEFT JOIN host_security_script_generation g ON g.session_id=s.id
                WHERE s.id=? LIMIT 2
                """, (rs, n) -> {
            if (!sessionId.equals(rs.getString("id"))) throw conflict();
            var review = rs.getString("review_incident_ref");
            var scan = investigation(rs, sessionId);
            boolean investigation = scan != null || rs.getString("reserved") != null;
            Operations start = null;
            var origin = OpsStartOrigin.read(rs, "wake_version");
            if (rs.getString("started") != null) {
                if (!sessionId.equals(rs.getString("started"))) throw conflict();
                start = new Operations(rs.getLong("plan_id"), rs.getLong("plan_version"), rs.getLong("actor_id"),
                        rs.getObject("incident_id", Long.class), rs.getString("run_id"), origin);
            }
            var incident = rs.getObject("linked_incident", Long.class);
            if (incident != null) {
                if (!sessionId.equals(rs.getString("linked_session"))) throw conflict();
                var linked = new Operations(rs.getLong("linked_plan"), rs.getObject("plan_version", Long.class),
                        rs.getLong("linked_actor"), incident, rs.getString("run_id"), origin);
                if (start != null && !start.equals(linked)) throw conflict();
                start = linked;
            }
            if (start != null && (start.actorId() != rs.getLong("user_id") || review != null || investigation)) {
                throw conflict();
            }
            return new ChatSessionLinks(start, review, investigation, scan, generation(rs, sessionId));
        }, sessionId);
        if (rows.size() > 1) throw conflict();
        return rows.isEmpty() ? NONE : rows.get(0);
    }

    private static FindingScriptRef generation(ResultSet rs, String sessionId) throws SQLException {
        String linked = rs.getString("generation_session");
        if (linked == null) return null;
        String first = rs.getString("first_run_id");
        long actor = rs.getLong("generation_actor");
        if (!sessionId.equals(linked) || actor != rs.getLong("user_id") || first == null || first.isBlank()
                || rs.getString("parent_session_id") != null || rs.getString("resource_agent_id") != null
                || rs.getObject("workspace_cluster_id") != null) throw conflict();
        try {
            return new FindingScriptRef(rs.getLong("finding_id"), rs.getString("agent_id"), rs.getLong("generation"),
                    HostSecurityScriptKind.valueOf(rs.getString("kind")), actor);
        } catch (IllegalArgumentException | NullPointerException invalid) {
            throw conflict();
        }
    }

    private static InvestigationRef investigation(ResultSet rs, String sessionId) throws SQLException {
        Long id = rs.getObject("scan_id", Long.class);
        Long slot = rs.getObject("slot_id", Long.class);
        String reserved = rs.getString("reserved");
        String bound = rs.getString("bound_session");
        long owner = rs.getLong("user_id");
        if (slot != null && !slot.equals(id) || bound != null && !sessionId.equals(bound)
                || reserved != null && (!sessionId.equals(reserved) || rs.getLong("reserved_by") != owner
                    || !Objects.equals(id, rs.getObject("reserved_scan", Long.class)))) throw conflict();
        if (id == null) return null;
        String active = rs.getString("active_session_id");
        if (!sessionId.equals(rs.getString("ai_session_id")) || owner != rs.getLong("actor_user_id")
                || active != null && !sessionId.equals(active)) throw conflict();
        try {
            return new InvestigationRef(id, owner, HostSecurityScanType.valueOf(rs.getString("scan_type")),
                    rs.getObject("scheduled_task_id", Long.class), rs.getString("occurrence_id"));
        } catch (IllegalArgumentException invalid) {
            throw conflict();
        }
    }

    void requireInvestigation(ChatLaunch.Investigation start) {
        var schedule = start.schedule();
        var expected = new InvestigationRef(start.scanId(), start.actorId(), start.type(),
                schedule == null ? null : schedule.taskId(), schedule == null ? null : schedule.occurrenceId());
        if (!expected.equals(scan)) throw new ChatAdmissionRejection(409, "SCAN_RUN_BINDING_CONFLICT");
    }

    public ChatSessionLinks requireCurrent(JdbcTemplate jdbc, String sessionId) {
        if (!equals(read(jdbc, sessionId))) throw conflict();
        return this;
    }

    /** A generation may resume its first turn, but may never start a second one. */
    void requireGenerationTurn(JdbcTemplate jdbc, String sessionId, long actor, String runId, boolean first) {
        if (generation == null || generation.actorId() != actor) throw conflict();
        var matches = jdbc.query("""
                SELECT g.first_run_id,initial.run_id,a.run_id FROM host_security_script_generation g
                JOIN ai_chat_run_attempt initial ON initial.run_id=g.first_run_id AND initial.session_id=g.session_id
                JOIN ai_chat_turn t ON t.id=initial.turn_id AND t.session_id=g.session_id AND t.user_id=g.actor_id
                JOIN ai_chat_run_attempt a ON a.turn_id=t.id AND a.session_id=t.session_id AND a.run_id=t.active_run_id
                WHERE g.session_id=? AND g.actor_id=? AND a.run_id=? AND initial.attempt_no=1
                  AND t.finished_at IS NULL AND a.finished_at IS NULL
                """, (rs, n) -> rs.getString(1).equals(rs.getString(2)) && runId.equals(rs.getString(3))
                        && (!first || runId.equals(rs.getString(1))), sessionId, actor, runId);
        if (!matches.equals(List.of(true))) throw conflict();
    }

    /** A later user turn in an operations session is not a worker launch. */
    boolean startupTurn(JdbcTemplate jdbc, String sessionId, long actor, String attemptId) {
        if (operations == null) return false;
        if (operations.firstRunId() == null || operations.actorId() != actor) throw conflict();
        var origins = jdbc.queryForList("""
                SELECT first_run.run_id FROM ai_chat_run_attempt current_run
                JOIN ai_chat_turn t ON t.id=current_run.turn_id AND t.session_id=current_run.session_id
                JOIN ai_chat_run_attempt first_run ON first_run.turn_id=t.id AND first_run.session_id=t.session_id
                WHERE current_run.run_id=? AND t.session_id=? AND t.user_id=? AND first_run.attempt_no=1
                """, String.class, attemptId, sessionId, actor);
        if (origins.size() != 1) throw conflict();
        return operations.firstRunId().equals(origins.get(0));
    }

    void requireUnboundStart(long actor) {
        if (operations == null || operations.actorId() != actor || operations.planVersion() == null
                || operations.firstRunId() != null || operations.origin() == null
                || !operations.origin().validFor(actor, operations.incidentId())) throw conflict();
    }

    /** The worker has already locked and bound its claim. Only the first run may populate this root. */
    ChatSessionLinks requireStarted(JdbcTemplate jdbc, String sessionId, long actor, String runId, boolean beforeInput) {
        requireUnboundStart(actor);
        var expected = new ChatSessionLinks(new Operations(operations.planId(), operations.planVersion(), actor,
                operations.incidentId(), runId, operations.origin()), null, false);
        expected.requireCurrent(jdbc, sessionId);
        var matches = jdbc.queryForList("""
                SELECT o.run_id FROM ai_ops_start o
                JOIN ai_chat_session s ON s.id=o.session_id AND s.user_id=o.actor_id
                JOIN ai_chat_run_snapshot r ON r.session_id=s.id AND r.run_id=o.run_id
                JOIN ai_chat_run_attempt a ON a.run_id=o.run_id AND a.session_id=s.id AND a.attempt_no=1
                JOIN ai_chat_turn t ON t.id=a.turn_id AND t.session_id=s.id AND t.user_id=o.actor_id
                WHERE s.id=? AND o.actor_id=? AND o.run_id=? AND o.status='RUNNING'
                  AND o.claim_token IS NULL AND o.lease_until IS NULL
                  AND s.parent_session_id IS NULL AND s.archived_at IS NULL AND s.resource_agent_id IS NULL
                  AND s.workspace_cluster_id IS NULL AND s.review_incident_ref IS NULL
                  AND r.status='RUNNING' AND r.finished=FALSE AND a.status='RUNNING' AND a.finished_at IS NULL
                  AND t.active_run_id=o.run_id AND t.status='RUNNING' AND t.finished_at IS NULL
                  AND (o.incident_id IS NULL OR EXISTS (SELECT 1 FROM ai_ops_incident i
                       WHERE i.id=o.incident_id AND i.session_id=s.id AND i.plan_id=o.plan_id AND i.actor_id=o.actor_id))
                  AND NOT EXISTS (SELECT 1 FROM host_security_scan h WHERE h.ai_run_id=o.run_id)
                  AND NOT EXISTS (SELECT 1 FROM ai_chat_run_snapshot x WHERE x.session_id=s.id AND x.run_id<>o.run_id)
                  AND NOT EXISTS (SELECT 1 FROM ai_chat_run_attempt b WHERE b.session_id=s.id AND b.run_id<>o.run_id)
                  AND NOT EXISTS (SELECT 1 FROM ai_chat_turn u WHERE u.session_id=s.id AND u.id<>t.id)
                  AND (?=FALSE OR NOT EXISTS (SELECT 1 FROM ai_chat_message m WHERE m.session_id=s.id))
                """, String.class, sessionId, actor, runId, beforeInput);
        if (!matches.equals(List.of(runId))) throw conflict();
        return expected;
    }

    private static ChatAdmissionRejection conflict() {
        return new ChatAdmissionRejection(409, "SESSION_BINDING_CONFLICT");
    }
}
