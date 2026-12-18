package com.easyshell.server.ai.service;

import com.easyshell.server.ai.memory.ExperienceGeneration;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.common.exception.BusinessException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.*;
import java.util.regex.Pattern;

/** Durable notification facts for run completion/failure, pending questions and risk approvals. */
@Service
public class ChatNotificationService {
    private static final Logger log = LoggerFactory.getLogger(ChatNotificationService.class);
    private static final int MAX_LIST = 100;
    private static final int MAX_STORM_WINDOW_SECONDS = 60;
    private static final String EXPERIENCE_GENERATION = "EXPERIENCE_GENERATION";
    private static final Pattern PENDING_TASK_ID = Pattern.compile("task_[a-f0-9]{16}");
    private static final Pattern PAGE_CURSOR = Pattern.compile("([^|]{1,32})\\|([^|]{1,64})");
    static final int QUESTION_NOTICE_BATCH = 500;
    private static final String TERMINAL_QUESTION_NOTICE = """
            n.kind='QUESTION_PENDING' AND n.state='UNREAD' AND EXISTS (
                SELECT 1 FROM ai_chat_question q WHERE q.id=n.request_id AND q.session_id=n.session_id
                  AND (q.requested_by=n.user_id OR (q.requested_by IS NULL AND q.request_type<>'MCP_APPROVAL'))
                  AND q.state IN ('ANSWERED','REJECTED','SKIPPED','CANCELLED','EXPIRED'))
            """;

    private final JdbcTemplate jdbc;
    private final SensitiveDataFilter filter;
    private io.micrometer.core.instrument.MeterRegistry metrics;
    private String questionNoticeCursor = "";

    public ChatNotificationService(JdbcTemplate jdbc, SensitiveDataFilter filter) {
        this.jdbc = jdbc;
        this.filter = filter;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setMetrics(io.micrometer.core.instrument.MeterRegistry metrics) { this.metrics = metrics; }

    public record NotificationView(String id, String sessionId, String groupSessionId, String runId,
                                    String requestId, String kind, String title, String body, String state,
                                    String createdAt, String readAt, String requestState,
                                    Long createdAtEpochMs, String pendingTaskId,
                                    NoticeEvent.Code eventCode, NoticeEvent.Params eventParams) {}

    public record NotificationPage(List<NotificationView> items, String nextCursor) {}

    private record SessionInfo(Long userId, String parentSessionId, boolean configuration,
                               boolean incident, boolean scanRun) {}

    /** Terminal run notification; child storms collapse into one unread group event per minute. */
    public void runFinished(String sessionId, String runId, String status) {
        if (!"COMPLETED".equals(status) && !"FAILED".equals(status)) return;
        SessionInfo session = session(sessionId, runId);
        // Operations and scan listeners verify the business outcome after the model turn.
        if (session == null || session.incident() || session.scanRun()
                || session.configuration() && "COMPLETED".equals(status)) return;
        String kind = "FAILED".equals(status) ? "RUN_FAILED" : "RUN_COMPLETED";
        String label = "FAILED".equals(status) ? "Run failed" : "Run completed";
        String body = "FAILED".equals(status) ? "The AI run did not complete. Open the session to see why." : "The AI run completed.";
        if (session.parentSessionId() != null) {
            root(session).ifPresent(rootId -> createGrouped(session.userId(), rootId, sessionId, runId,
                    null, kind, label, body));
        } else {
            create(session.userId(), sessionId, sessionId, runId, null, kind,
                    label, body, "run:" + runId + ":" + kind);
        }
    }

    public void questionPending(Long userId, String sessionId, String runId, String questionId, String text) {
        SessionInfo session = session(sessionId, runId);
        if (session == null || session.incident()) return;
        String summary = excerpt(text, 240);
        create(userId, sessionId, rootId(session), runId, questionId, "QUESTION_PENDING",
                "Your answer is needed", summary, "question:" + questionId);
    }

    public void approvalPending(Long userId, String sessionId, String taskId, String confirmationId,
                                String risk, int targetCount) {
        SessionInfo session = session(sessionId, null);
        String title = "Risk approval required";
        String body = "This operation requires approval" + (risk == null || risk.isBlank() ? "" : " (" + excerpt(risk, 24) + ")")
                + ". Target hosts: " + targetCount + ".";
        // Keep the confirmation ID for deduplication and resolution. Its immutable
        // pending_task_id is projected at read time, including for existing notices.
        create(userId, sessionId, rootId(session), null, confirmationId, "APPROVAL_PENDING",
                title, body, "approval:" + confirmationId);
    }

    public void resolveRequest(String requestId) {
        if (requestId == null || requestId.isBlank()) return;
        try {
            jdbc.update("UPDATE ai_chat_notification SET state='READ', read_at=NOW(6) "
                    + "WHERE request_id=? AND state='UNREAD'", requestId);
        } catch (RuntimeException failure) {
            reportFailure("chat-notification-resolve", failure);
        }
    }

    /** Repair missed post-commit callbacks and notices published after a decision. */
    @Scheduled(fixedDelay = 15000)
    public void reconcileTerminalQuestions() {
        try {
            // There is no global kind/state index. Page the primary key, including nonmatches,
            // so each sweep is bounded and a full page of live questions cannot starve repairs.
            record Notice(String id, boolean stale) {}
            var page = jdbc.query("SELECT n.id, CASE WHEN " + TERMINAL_QUESTION_NOTICE
                            + " THEN 1 ELSE 0 END FROM ai_chat_notification n WHERE n.id>? ORDER BY n.id LIMIT ?",
                    (rs, i) -> new Notice(rs.getString(1), rs.getBoolean(2)), questionNoticeCursor, QUESTION_NOTICE_BATCH);
            var ids = page.stream().filter(Notice::stale).map(Notice::id).toList();
            if (!ids.isEmpty()) {
                String placeholders = String.join(",", Collections.nCopies(ids.size(), "?"));
                jdbc.update("UPDATE ai_chat_notification n SET state='READ', read_at=NOW(6) WHERE n.id IN ("
                        + placeholders + ") AND " + TERMINAL_QUESTION_NOTICE, ids.toArray());
            }
            // Retry the same page on failure. Restarting at the beginning is safe.
            questionNoticeCursor = page.size() < QUESTION_NOTICE_BATCH ? "" : page.get(page.size() - 1).id();
        } catch (RuntimeException failure) {
            reportFailure("chat-question-notification-reconcile", failure);
        }
    }

    /** In-app monitor alert linked to /monitor?probeId=...; uses the same durable notification table. */
    public boolean monitorAlert(Long userId, Long probeId, String title, String body, String dedupeKey, NoticeEvent event) {
        if (userId == null || userId <= 0 || probeId == null || probeId <= 0
                || dedupeKey == null || dedupeKey.isBlank()) return false;
        return create(userId, null, null, null, "monitor-probe:" + probeId, "MONITOR_ALERT",
                title == null || title.isBlank() ? "Monitor alert" : title,
                body == null ? "" : body, dedupeKey, event);
    }

    public boolean operationsNotice(Long userId, String sessionId, long incidentId, boolean actionRequired,
                                    String title, String body, String dedupeKey) {
        return operationsNotice(userId, sessionId, incidentId, actionRequired, title, body, dedupeKey, null);
    }

    public boolean operationsNotice(Long userId, String sessionId, long incidentId, boolean actionRequired,
                                    String title, String body, String dedupeKey, NoticeEvent event) {
        if (userId == null || userId <= 0 || incidentId <= 0) return false;
        String requestId = actionRequired ? "ai-ops-wait:" + incidentId : "ai-ops:" + incidentId;
        return create(userId, sessionId, sessionId, null, requestId, "AI_OPS", title, body, dedupeKey, event);
    }

    /** Host lifecycle fact in the same durable bell/task center. Title/body are stable codes. */
    public boolean hostOperation(Long userId, String kind, String body, String dedupe, String requestId) {
        if (userId == null || userId <= 0 || kind == null || !kind.startsWith("HOST_")
                || dedupe == null || dedupe.isBlank()) return false;
        try {
            int updated = jdbc.update("UPDATE ai_chat_notification SET title=?,body=?,kind=?,request_id=?,"
                            + "state='UNREAD',read_at=NULL,created_at=NOW(6) WHERE user_id=? AND dedupe_key=?",
                    kind, excerpt(body == null ? "" : body, 500), kind, requestId, userId, dedupe);
            if (updated == 1) return true;
        } catch (RuntimeException unavailable) {
            log.warn("HOST_NOTIFICATION_UPDATE_FAILED kind={} exceptionClass={}", kind,
                    unavailable.getClass().getSimpleName());
        }
        return create(userId, null, null, null, requestId, kind, kind, body == null ? "" : body, dedupe);
    }

    public boolean securityEvent(Long userId, String sessionId, String title, String body,
                                 String dedupeKey) {
        if (userId == null || userId <= 0 || dedupeKey == null || dedupeKey.isBlank()) return false;
        String requestId = extractSecurityRequestId(dedupeKey);
        return create(userId, sessionId, null, null, requestId, "SECURITY_ALERT",
                title == null || title.isBlank() ? "主机安全提醒" : title,
                body == null ? "" : body, dedupeKey);
    }

    /**
     * In-app investigation lifecycle notification (completed, partial, failed, waiting) linked
     * directly to {@code /security/scans/:scanId} via {@code requestId = "security-scan:<id>"}.
     */
    public boolean securityScanLifecycle(Long userId, String sessionId, Long scanId,
                                         String title, String body, String dedupeKey) {
        if (userId == null || userId <= 0 || scanId == null || scanId <= 0
                || dedupeKey == null || dedupeKey.isBlank()) {
            return false;
        }
        return create(userId, sessionId, null, null, "security-scan:" + scanId, "SECURITY_ALERT",
                title == null || title.isBlank() ? "主机安全调查动态" : title,
                body == null ? "" : body, dedupeKey);
    }

    private static String extractSecurityRequestId(String dedupeKey) {
        if (dedupeKey == null) return null;
        if (dedupeKey.startsWith("security:scan:")) {
            String rest = dedupeKey.substring("security:scan:".length());
            int colon = rest.indexOf(':');
            String id = colon > 0 ? rest.substring(0, colon) : rest;
            if (id.matches("\\d+")) return "security-scan:" + id;
        }
        if (dedupeKey.startsWith("security:finding:")) {
            String rest = dedupeKey.substring("security:finding:".length());
            int colon = rest.indexOf(':');
            String id = colon > 0 ? rest.substring(0, colon) : rest;
            if (id.matches("\\d+")) return "security-finding:" + id;
        }
        return null;
    }

    public boolean experienceGeneration(Long userId, ExperienceGeneration progress) {
        String dedupe = "experience-generation:" + progress.id();
        String totals = "%d,%d,%d,%d".formatted(progress.total(), progress.saved(), progress.skipped(), progress.failed());
        if (progress.state() == ExperienceGeneration.State.QUEUED) {
            return create(userId, null, null, null, progress.id(), EXPERIENCE_GENERATION, progress.state().name(), totals, dedupe);
        }
        try {
            int updated;
            if (progress.active()) {
                updated = jdbc.update("UPDATE ai_chat_notification SET title=?,body=? WHERE user_id=? AND dedupe_key=?",
                        progress.state().name(), totals, userId, dedupe);
            } else {
                updated = jdbc.update("UPDATE ai_chat_notification SET title=?,body=?,state='UNREAD',read_at=NULL,created_at=? "
                                + "WHERE user_id=? AND dedupe_key=?", progress.state().name(), totals,
                        LocalDateTime.now(), userId, dedupe);
            }
            return updated != 0 || create(userId, null, null, null, progress.id(), EXPERIENCE_GENERATION,
                    progress.state().name(), totals, dedupe);
        } catch (RuntimeException failure) {
            reportFailure("experience-generation", failure);
            return false;
        }
    }

    public ExperienceGeneration latestExperienceGeneration(Long userId) {
        return jdbc.query("SELECT request_id,title,body FROM ai_chat_notification WHERE user_id=? AND kind=? "
                        + "ORDER BY created_at DESC,id DESC LIMIT 1", rs -> {
            if (!rs.next()) return null;
            String[] counts = rs.getString(3).split(",", -1);
            return new ExperienceGeneration(rs.getString(1), ExperienceGeneration.State.valueOf(rs.getString(2)),
                    Integer.parseInt(counts[0]), Integer.parseInt(counts[1]), Integer.parseInt(counts[2]), Integer.parseInt(counts[3]));
        }, userId, EXPERIENCE_GENERATION);
    }

    public void interruptExperienceGeneration() {
        try {
            jdbc.update("UPDATE ai_chat_notification SET title='INTERRUPTED',state='UNREAD',read_at=NULL,created_at=? "
                    + "WHERE kind=? AND title IN ('QUEUED','RUNNING')", LocalDateTime.now(), EXPERIENCE_GENERATION);
        } catch (RuntimeException failure) {
            reportFailure("experience-generation-recovery", failure);
        }
    }

    public List<NotificationView> list(Long userId, String excludeSessionId, int limit) {
        return page(userId, excludeSessionId, limit, false, null).items();
    }

    public NotificationPage page(Long userId, String excludeSessionId, int limit, boolean unreadOnly, String cursor) {
        int bounded = Math.max(1, Math.min(MAX_LIST, limit));
        List<Object> args = new ArrayList<>();
        args.add(userId);
        String sql = """
                SELECT n.id, n.session_id, n.group_session_id, n.run_id, n.request_id, n.kind,
                       n.title, n.body, n.state, n.created_at, n.read_at, n.event_json,
                       COALESCE(q.state, c.status) AS request_state, c.pending_task_id
                  FROM ai_chat_notification n
                  LEFT JOIN ai_chat_question q ON n.kind='QUESTION_PENDING' AND q.id=n.request_id
                  LEFT JOIN dispatch_confirmation c ON n.kind='APPROVAL_PENDING'
                       AND c.id=n.request_id AND c.submitted_by=n.user_id
                 WHERE n.user_id=?
                """;
        if (unreadOnly) sql += " AND n.state='UNREAD'";
        if (blank(excludeSessionId) != null) {
            sql += " AND (n.session_id IS NULL OR n.session_id<>?)";
            args.add(excludeSessionId);
        }
        // Preserve database precision and break ties by ID. An earlier page may have
        // been marked read or received new entries before the next page is requested.
        if (cursor != null) {
            var parts = PAGE_CURSOR.matcher(cursor);
            if (!parts.matches()) throw new BusinessException(400, "INVALID_NOTIFICATION_CURSOR");
            Timestamp at;
            try {
                at = Timestamp.from(Instant.parse(parts.group(1)));
            } catch (DateTimeException | IllegalArgumentException invalid) {
                throw new BusinessException(400, "INVALID_NOTIFICATION_CURSOR");
            }
            sql += " AND (n.created_at<? OR (n.created_at=? AND n.id<?))";
            Collections.addAll(args, at, at, parts.group(2));
        }
        args.add(bounded + 1);
        var rows = jdbc.query(sql + " ORDER BY n.created_at DESC, n.id DESC LIMIT ?", (rs, n) -> {
                    String taskId = rs.getString("pending_task_id");
                    var createdAt = rs.getTimestamp("created_at");
                    String kind = rs.getString("kind");
                    var event = NoticeEvent.decode(rs.getString("event_json"), kind, filter);
                    return new NotificationView(rs.getString("id"), rs.getString("session_id"),
                            rs.getString("group_session_id"), rs.getString("run_id"), rs.getString("request_id"),
                            kind, rs.getString("title"), rs.getString("body"), rs.getString("state"),
                            text(createdAt), text(rs.getTimestamp("read_at")), rs.getString("request_state"),
                            epoch(createdAt), taskId != null && PENDING_TASK_ID.matcher(taskId).matches() ? taskId : null,
                            event == null ? null : event.eventCode(), event == null ? null : event.eventParams());
                }, args.toArray());
        if (rows.size() <= bounded) return new NotificationPage(rows, null);
        var last = rows.get(bounded - 1);
        return new NotificationPage(rows.subList(0, bounded), last.createdAt() + "|" + last.id());
    }

    public int unread(Long userId, String excludeSessionId) {
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM ai_chat_notification WHERE user_id=? "
                        + "AND state='UNREAD' AND (? IS NULL OR session_id IS NULL OR session_id<>?)", Integer.class,
                userId, blank(excludeSessionId), blank(excludeSessionId));
        return count == null ? 0 : count;
    }

    public int markRead(Long userId, List<String> ids) {
        if (ids == null || ids.isEmpty()) return 0;
        List<String> bounded = ids.stream().filter(Objects::nonNull).distinct().limit(200).toList();
        if (bounded.isEmpty()) return 0;
        String placeholders = String.join(",", Collections.nCopies(bounded.size(), "?"));
        List<Object> args = new ArrayList<>();
        args.add(userId);
        args.addAll(bounded);
        return jdbc.update("UPDATE ai_chat_notification SET state='READ', read_at=NOW(6) "
                + "WHERE user_id=? AND state='UNREAD' AND id IN (" + placeholders + ")", args.toArray());
    }

    public int markAllRead(Long userId) {
        return markAllRead(userId, null);
    }

    public int markAllRead(Long userId, String excludeSessionId) {
        return jdbc.update("UPDATE ai_chat_notification SET state='READ', read_at=NOW(6) "
                + "WHERE user_id=? AND state='UNREAD' AND (? IS NULL OR session_id IS NULL OR session_id<>?)",
                userId, blank(excludeSessionId), blank(excludeSessionId));
    }

    public int markSessionRead(Long userId, String sessionId) {
        if (sessionId == null || sessionId.isBlank()) return 0;
        return jdbc.update("UPDATE ai_chat_notification SET state='READ', read_at=NOW(6) "
                + "WHERE user_id=? AND session_id=? AND state='UNREAD'", userId, sessionId);
    }

    private void createGrouped(Long userId, String rootId, String sessionId, String runId, String requestId,
                               String kind, String title, String body) {
        long bucket = System.currentTimeMillis() / 1000 / MAX_STORM_WINDOW_SECONDS;
        create(userId, sessionId, rootId, runId, requestId, kind, title, body,
                "group:" + rootId + ":" + kind + ":" + bucket);
    }

    private boolean create(Long userId, String sessionId, String groupId, String runId, String requestId,
                           String kind, String title, String body, String dedupe) {
        return create(userId, sessionId, groupId, runId, requestId, kind, title, body, dedupe, null);
    }

    private boolean create(Long userId, String sessionId, String groupId, String runId, String requestId,
                           String kind, String title, String body, String dedupe, NoticeEvent event) {
        try {
            jdbc.update("INSERT INTO ai_chat_notification(id,user_id,session_id,group_session_id,run_id,"
                            + "request_id,kind,title,body,state,dedupe_key,created_at,event_json) "
                            + "VALUES(?,?,?,?,?,?,?,?,?,'UNREAD',?,?,?)",
                    UUID.randomUUID().toString(), userId, sessionId, groupId, runId, requestId, kind,
                    excerpt(title, 200), excerpt(body, 500), dedupe,
                    LocalDateTime.now(), event == null ? null : event.encode(kind, filter));
            return true;
        } catch (DuplicateKeyException duplicate) {
            // Same event or same storm bucket; the existing unread fact is authoritative.
            return true;
        } catch (RuntimeException unavailable) {
            log.warn("AI_CHAT_NOTIFICATION_WRITE_FAILED kind={} exceptionClass={}",
                    kind, unavailable.getClass().getSimpleName());
            if (metrics != null) {
                metrics.counter("easyshell.ai.notification.failures", "stage", "write").increment();
            }
            return false;
        }
    }

    private void reportFailure(String stage, RuntimeException failure) {
        log.warn("AI_CHAT_NOTIFICATION_FAILED stage={} exceptionClass={}", stage,
                failure.getClass().getSimpleName());
        if (metrics != null) {
            metrics.counter("easyshell.ai.notification.failures", "stage", stage).increment();
        }
    }

    private SessionInfo session(String sessionId, String runId) {
        if (sessionId == null || sessionId.isBlank()) return null;
        return jdbc.query("""
                SELECT s.user_id,s.parent_session_id,
                       a.session_id IS NOT NULL AND a.incident_id IS NULL,
                       a.incident_id IS NOT NULL OR i.id IS NOT NULL,
                       EXISTS (SELECT 1 FROM host_security_scan h WHERE h.ai_run_id=?
                               AND h.ai_session_id=s.id AND h.actor_user_id=s.user_id)
                FROM ai_chat_session s
                LEFT JOIN ai_ops_start a ON a.session_id=s.id AND a.actor_id=s.user_id
                LEFT JOIN ai_ops_incident i ON i.session_id=s.id AND i.actor_id=s.user_id
                WHERE s.id=?
                """, rs -> rs.next() ? new SessionInfo(rs.getLong(1), rs.getString(2),
                rs.getBoolean(3), rs.getBoolean(4), rs.getBoolean(5)) : null, runId, sessionId);
    }

    private Optional<String> root(SessionInfo session) {
        return root(session.parentSessionId());
    }

    private String rootId(SessionInfo session) {
        return session == null ? null : root(session).orElse(session.parentSessionId());
    }

    private Optional<String> root(String start) {
        String current = start;
        for (int depth = 0; current != null && depth < 32; depth++) {
            String parent = jdbc.query("SELECT parent_session_id FROM ai_chat_session WHERE id=?",
                    rs -> rs.next() ? rs.getString(1) : null, current);
            if (parent == null) return Optional.of(current);
            current = parent;
        }
        return Optional.empty();
    }

    private String excerpt(String value, int max) {
        String filtered = filter.filter(value == null ? "" : value).replaceAll("\\s+", " ").trim();
        return filtered.length() <= max ? filtered : filtered.substring(0, Math.max(0, max - 1)) + "…";
    }

    private static String blank(String value) { return value == null || value.isBlank() ? null : value; }
    private static String text(java.sql.Timestamp value) { return value == null ? null : value.toInstant().toString(); }
    private static Long epoch(java.sql.Timestamp value) {
        return value == null ? null : value.toInstant().toEpochMilli();
    }
}
