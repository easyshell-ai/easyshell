package com.easyshell.server.monitor.service;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.monitor.model.MonitorProbe;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;

import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.Objects;
import java.util.UUID;

/** All mutating operations run under the probe mutex, before handing work to Task or the network. */
final class MonitorRunAdmission {
    private static final Logger log = LoggerFactory.getLogger(MonitorRunAdmission.class);
    static final int SHELL_LIMIT = 8;
    static final int TARGET_LIMIT = 2;
    private static final int SEND_SECONDS = 15;
    private static final String IN_FLIGHT = """
            FROM monitor_probe_run WHERE dispatch_state IN ('BOUND','UNBOUND')
                OR (dispatch_state='UNKNOWN' AND result_deadline>CURRENT_TIMESTAMP(6))
            """;
    private final JdbcTemplate jdbc;
    private final MonitorProbeHistory history;
    private final ApplicationEventPublisher events;

    MonitorRunAdmission(JdbcTemplate jdbc, MonitorProbeHistory history, ApplicationEventPublisher events) {
        this.jdbc = jdbc;
        this.history = history;
        this.events = events;
    }

    int available() {
        return SHELL_LIMIT - jdbc.queryForObject("SELECT COUNT(*) " + IN_FLIGHT, Integer.class);
    }

    private boolean admitShell(String agent) {
        jdbc.queryForObject("SELECT id FROM monitor_shell_window WHERE id=1 FOR UPDATE", Integer.class);
        return jdbc.queryForObject("SELECT COUNT(*),COUNT(CASE WHEN dispatch_agent_id=? THEN 1 END) " + IN_FLIGHT,
                (rs, n) -> rs.getLong(1) < SHELL_LIMIT && rs.getLong(2) < TARGET_LIMIT, agent);
    }

    void backoff(MonitorProbe probe, LocalDateTime now) {
        jdbc.update("UPDATE monitor_probe SET next_run_at=? WHERE id=?",
                now.plusSeconds(Math.max(30, probe.getIntervalSeconds())), probe.getId());
    }

    record Window(LocalDateTime now, Long rawCount, boolean replay, Open open) {}

    /** Read the database clock, intent and current run together, after taking the source mutex. */
    Window inspect(MonitorProbe probe, String key) {
        return jdbc.queryForObject("""
                SELECT CURRENT_TIMESTAMP(6),p.raw_run_count,k.id,k.probe_version,
                       r.id,r.probe_version,r.lease_until,r.dispatch_state
                FROM monitor_probe p
                LEFT JOIN monitor_probe_run k ON k.probe_id=p.id AND k.intent_key=?
                LEFT JOIN monitor_probe_run r ON r.probe_id=p.id AND r.status='RUNNING'
                WHERE p.id=? LIMIT 1
                """, (rs, n) -> {
            boolean replay = rs.getObject(3) != null;
            if (replay && !probe.getVersion().equals(rs.getObject(4, Long.class))) {
                throw new BusinessException(409, "MONITOR_RUN_KEY_CONFLICT");
            }
            Open open = rs.getObject(5) == null ? null : new Open(rs.getLong(5), rs.getLong(6),
                    rs.getObject(7, LocalDateTime.class), rs.getString(8));
            // Expiring a previous network lease can trim history. Recount on that rare path.
            return new Window(rs.getObject(1, LocalDateTime.class), open == null ? rs.getObject(2, Long.class) : null,
                    replay, open);
        }, key, probe.getId());
    }

    boolean busy(MonitorProbe probe, Window window) {
        // A Shell lease is never proof of non-execution, even if no binding is visible yet.
        Open row = window.open();
        if (row == null) return false;
        LocalDateTime now = window.now();
        if ("SHELL".equals(probe.getKind()) || row.dispatch() != null
                || row.lease() != null && row.lease().isAfter(now)) return true;
        if (jdbc.update("""
                UPDATE monitor_probe_run SET status='UNKNOWN',finished_at=?,error_code='RUN_LEASE_EXPIRED',lease_until=NULL
                WHERE id=? AND status='RUNNING' AND dispatch_state IS NULL
                """, now, row.id()) == 1 && probe.isEnabled() && row.version() == probe.getVersion()) {
            events.publishEvent(new MonitorRunCompleted(probe.getId(), row.version(), row.id(), false));
            history.trimRaw(probe.getId());
        }
        return false;
    }

    static String manualKey(String requestKey) {
        if (requestKey == null) return null;
        if (!requestKey.matches("[!-~]{1,96}")) throw new BusinessException(400, "MONITOR_RUN_KEY_INVALID");
        // Keep opaque keys case-sensitive even on case-insensitive MySQL installations.
        return "manual:" + MonitorProbeEvidenceVerifier.sha256(requestKey);
    }

    Long claim(MonitorProbe probe, Window window, boolean manual, boolean approvedTrial,
               LocalDateTime retestAfter, String manualKey) {
        LocalDateTime now = window.now();
        boolean shell = "SHELL".equals(probe.getKind());
        if (shell && !admitShell(probe.getTargetAgentId())) return null;
        LocalDateTime due = manual ? null : Objects.requireNonNullElse(probe.getNextRunAt(), now);
        long interval = probe.getIntervalSeconds();
        long skipped = manual ? 0 : ChronoUnit.SECONDS.between(due, now) / interval;
        Long count = history.nextRawCount(probe.getId(), window.rawCount(), skipped > 0 ? 2 : 1);
        if (count == null) {
            log.warn("MONITOR_HISTORY_BACKPRESSURE probe={}", probe.getId());
            if (!manual) backoff(probe, now);
            return null;
        }
        if (skipped > 0) {
            long gap = insert(probe, now, "SKIPPED", null, due, false);
            jdbc.update("""
                    UPDATE monitor_probe_run SET status='UNKNOWN',finished_at=?,lease_until=NULL,
                        error_code='MISSED_SLOTS',message=? WHERE id=?
                    """, now, "Missed scheduled slots: " + skipped, gap);
            events.publishEvent(new MonitorRunCompleted(probe.getId(), probe.getVersion(), gap, false));
            due = due.plusSeconds(interval * skipped);
        }
        if (manual) {
            jdbc.update("UPDATE monitor_probe SET raw_run_count=? WHERE id=?", count, probe.getId());
        } else {
            LocalDateTime next = due.plusSeconds(interval);
            if (probe.getNextRunAt() == null) {
                // Spread a newly created cohort once. All later advances use the persisted slot as their origin.
                next = next.plusNanos(Math.floorMod(probe.getId() * 2654435761L, interval * 1000) * 1_000_000);
            }
            jdbc.update("UPDATE monitor_probe SET next_run_at=?,raw_run_count=? WHERE id=?", next, count, probe.getId());
            if (skipped > 0) history.trimRaw(probe.getId(), count);
        }
        boolean trial = probe.isManaged() && !probe.isEnabled();
        String intent = !manual ? "SCHEDULED" : trial ? "TRIAL" : retestAfter != null ? "RETEST" : "MANUAL";
        String key = approvedTrial ? "trial:" + probe.getVersion() : manual
                ? Objects.requireNonNullElseGet(manualKey, () -> UUID.randomUUID().toString()) : null;
        if (retestAfter != null) {
            Integer number = jdbc.queryForObject("""
                    SELECT COUNT(*) FROM monitor_probe_run WHERE probe_id=? AND probe_version=? AND started_at>?
                    """, Integer.class, probe.getId(), probe.getVersion(), retestAfter);
            key = "retest:" + probe.getVersion() + ":" + retestAfter + ":" + number;
        }
        return insert(probe, now, intent, key, due, shell);
    }

    private long insert(MonitorProbe probe, LocalDateTime now, String intent, String key,
                        LocalDateTime slot, boolean shell) {
        int timeout = shell ? Math.max(5, probe.getTimeoutSeconds()) : probe.getTimeoutSeconds();
        long lease = ("TCP".equals(probe.getKind()) ? 10L : 1L) * timeout + 60;
        LocalDateTime sendBy = shell ? now.plusSeconds(SEND_SECONDS) : null;
        var generated = new GeneratedKeyHolder();
        jdbc.update(connection -> {
            var ps = connection.prepareStatement("""
                    INSERT INTO monitor_probe_run(probe_id,probe_version,collection_revision,status,started_at,lease_until,
                        run_intent,intent_key,scheduled_for,dispatch_state,next_check_at,send_deadline,result_deadline,
                        dispatch_actor_id,dispatch_agent_id,dispatch_generation,dispatch_timeout)
                    VALUES(?,?,?,'RUNNING',?,?,?,?,?,?,?,?,?,?,?,?,?)
                    """, new String[]{"id"});
            ps.setLong(1, probe.getId());
            ps.setLong(2, probe.getVersion());
            ps.setLong(3, probe.getCollectionRevision());
            ps.setObject(4, now);
            ps.setObject(5, now.plusSeconds(lease));
            ps.setString(6, intent);
            ps.setString(7, key);
            ps.setObject(8, slot);
            ps.setString(9, shell ? "UNBOUND" : null);
            ps.setObject(10, sendBy);
            ps.setObject(11, sendBy);
            ps.setObject(12, shell ? sendBy.plusSeconds(timeout + 15L) : null);
            ps.setObject(13, shell ? probe.getCreatedBy() : null);
            ps.setString(14, shell ? probe.getTargetAgentId() : null);
            ps.setObject(15, shell ? probe.getTargetGeneration() : null);
            ps.setObject(16, shell ? timeout : null);
            return ps;
        }, generated);
        return Objects.requireNonNull(generated.getKey()).longValue();
    }

    private record Open(long id, long version, LocalDateTime lease, String dispatch) {}
}
