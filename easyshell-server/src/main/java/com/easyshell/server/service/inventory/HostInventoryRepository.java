package com.easyshell.server.service.inventory;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.common.time.StorageTime;
import com.easyshell.server.service.HostAclService;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.List;

import static com.easyshell.server.service.inventory.HostInventoryService.RunStatus;
import static com.easyshell.server.service.inventory.HostInventoryService.Snapshot;

@Repository
class HostInventoryRepository {
    private static final TypeReference<List<HostInventoryProbe.Section>> SECTIONS = new TypeReference<>() {};
    private static final String RUN = """
            SELECT r.id,r.agent_id,r.generation,r.actor_id,r.task_id,r.job_id,r.status,r.started_at,r.deadline_at
            FROM host_inventory_run r
            """;
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final HostAclService acl;

    HostInventoryRepository(JdbcTemplate jdbc, ObjectMapper json, HostAclService acl) {
        this.jdbc = jdbc;
        this.json = json;
        this.acl = acl;
    }

    long requireHost(String agentId, long actor) {
        long generation = acl.activeGeneration(actor, agentId).orElseThrow(HostInventoryRepository::hostNotFound);
        if (!currentIdentity(agentId, generation, false)) throw hostNotFound();
        return generation;
    }

    void requireHost(String agentId, long generation, long actor, boolean lock) {
        if (!acl.isActiveGeneration(actor, agentId, generation) || !currentIdentity(agentId, generation, lock)) {
            throw hostNotFound();
        }
        if (lock && !jdbc.queryForList("SELECT status FROM sys_user WHERE id=? FOR UPDATE NOWAIT",
                Integer.class, actor).equals(List.of(1))) {
            throw new BusinessException(403, "Active user account required");
        }
    }

    boolean currentIdentity(String agentId, long generation, boolean lock) {
        return jdbc.queryForList("""
                SELECT agent_id FROM host_identity WHERE agent_id=? AND generation=? AND active=1 AND generation>0
                """ + (lock ? " FOR UPDATE" : ""), String.class, agentId, generation).equals(List.of(agentId));
    }

    void bind(String agentId, long generation, long actor, String taskId, String jobId,
              LocalDateTime started, LocalDateTime deadline) {
        if (jdbc.update("UPDATE task SET source='host_inventory' WHERE id=? AND created_by=?", taskId, actor) != 1) {
            throw new IllegalStateException("Inventory task source could not be recorded");
        }
        jdbc.update("""
                INSERT INTO host_inventory_run
                (agent_id,generation,actor_id,task_id,job_id,evidence_ref,status,started_at,deadline_at)
                VALUES (?,?,?,?,?,?,'PENDING',?,?)
                """, agentId, generation, actor, taskId, jobId, HostInventoryProbe.EVIDENCE_REF, started, deadline);
    }

    RunRecord run(String agentId, long generation, String taskId) {
        if (taskId == null) {
            return jdbc.query(RUN + " WHERE r.agent_id=? AND r.generation=? ORDER BY r.id DESC LIMIT 1",
                    HostInventoryRepository::mapRun, agentId, generation).stream().findFirst().orElse(null);
        }
        return jdbc.query(RUN + " WHERE r.agent_id=? AND r.generation=? AND r.task_id=?",
                HostInventoryRepository::mapRun, agentId, generation, taskId).stream()
                .filter(run -> taskId.equals(run.taskId())).findFirst().orElse(null);
    }

    Observation latest(String agentId, long generation) {
        return jdbc.query("""
                SELECT id,task_id,finished_at,sections_json FROM host_inventory_run
                WHERE agent_id=? AND generation=? AND status='COMPLETED'
                ORDER BY id DESC LIMIT 1
                """, (rs, row) -> new Observation(rs.getLong("id"),
                new Snapshot(rs.getString("task_id"), instant(time(rs, "finished_at")),
                        decodeSections(rs.getString("sections_json")))), agentId, generation)
                .stream().findFirst().orElse(null);
    }

    List<RunRecord> ready(LocalDateTime now) {
        return jdbc.query(RUN + """
                JOIN job j ON j.id=r.job_id
                LEFT JOIN job_send_attempt a ON a.job_id=r.job_id
                WHERE r.status IN ('PENDING','UNKNOWN')
                  AND ((a.state='RESULT' AND a.finished_at<=r.deadline_at)
                       OR (a.job_id IS NULL AND j.status IN (3,4) AND j.finished_at IS NOT NULL)
                       OR (r.status='PENDING' AND (r.deadline_at<=? OR j.status=6)))
                ORDER BY r.id LIMIT 16
                """, HostInventoryRepository::mapRun, now);
    }

    // Load the bounded body for preparation, then lock and recheck the binding and terminal
    // metadata in the publishing transaction. A RESULT attempt's body is immutable.
    Receipt receipt(RunRecord run, boolean includeOutput) {
        return jdbc.query("""
                SELECT r.evidence_ref,t.source,t.script_content,t.script_type,t.timeout_seconds,
                    j.status AS job_status,j.finished_at AS job_finished_at,
                    a.attempt_id,a.state AS send_state,a.started_at AS sent_at,a.finished_at AS received_at,
                    a.result_status,a.result_exit_code,a.result_coverage,
                    CASE WHEN ? AND a.state='RESULT' AND a.result_status=2 AND a.result_exit_code=0
                      AND a.result_coverage='COMPLETE' AND a.finished_at<=r.deadline_at AND OCTET_LENGTH(a.result_output)<=?
                      THEN a.result_output END AS verified_output
                FROM host_inventory_run r
                JOIN sys_user u ON u.id=r.actor_id AND u.status=1
                JOIN task t ON t.id=r.task_id AND t.created_by=r.actor_id AND t.total_count=1 AND t.script_id IS NULL
                JOIN task_target_snapshot s ON s.task_id=t.id AND s.completed=1 AND s.target_count=1
                JOIN task_target_snapshot_item i ON i.task_id=s.task_id AND i.agent_id=r.agent_id AND i.generation=r.generation
                JOIN job j ON j.id=r.job_id AND j.task_id=r.task_id AND j.agent_id=r.agent_id AND j.target_generation=r.generation
                LEFT JOIN job_send_attempt a ON a.job_id=j.id
                WHERE r.id=? AND r.agent_id=? AND r.generation=? AND r.actor_id=? AND r.task_id=? AND r.job_id=?
                  AND r.started_at=? AND r.deadline_at=? AND r.status IN ('PENDING','UNKNOWN')
                  AND (a.state IS NULL OR a.state<>'RESULT' OR
                       (t.status=2 AND t.finished_at IS NOT NULL AND j.status=2 AND j.exit_code=0 AND j.finished_at IS NOT NULL))
                  AND NOT EXISTS (SELECT 1 FROM task_target_snapshot_item other
                      WHERE other.task_id=s.task_id AND other.agent_id<>i.agent_id)
                  AND NOT EXISTS (SELECT 1 FROM job other WHERE other.task_id=t.id AND other.id<>j.id)
                  AND (a.job_id IS NULL OR (a.task_id=r.task_id AND a.agent_id=r.agent_id AND a.generation=r.generation
                      AND (a.auth_kind='BOUND' OR (a.auth_kind='LEGACY' AND j.bound_required=0))))
                """ + (includeOutput ? "" : " FOR UPDATE"), (rs, row) -> new Receipt(
                rs.getString("evidence_ref"), rs.getString("source"),
                rs.getString("script_content"), rs.getString("script_type"), rs.getInt("timeout_seconds"),
                rs.getInt("job_status"), time(rs, "job_finished_at"), rs.getString("attempt_id"),
                rs.getString("send_state"), time(rs, "sent_at"), time(rs, "received_at"),
                rs.getObject("result_status", Integer.class), rs.getObject("result_exit_code", Integer.class),
                rs.getString("result_coverage"), rs.getString("verified_output")), includeOutput,
                HostInventoryProbe.MAX_OUTPUT_BYTES, run.id(), run.agentId(), run.generation(), run.actor(),
                run.taskId(), run.jobId(), run.started(), run.deadline())
                .stream().findFirst().orElse(null);
    }

    void finish(RunRecord run, RunStatus status, LocalDateTime finished, String receiptId, String sections) {
        jdbc.update("""
                UPDATE host_inventory_run SET status=?,finished_at=?,receipt_id=?,sections_json=?
                WHERE id=? AND agent_id=? AND generation=? AND actor_id=? AND task_id=? AND job_id=?
                  AND started_at=? AND deadline_at=? AND status IN ('PENDING','UNKNOWN')
                """, status.name(), finished, receiptId, sections, run.id(), run.agentId(), run.generation(),
                run.actor(), run.taskId(), run.jobId(), run.started(), run.deadline());
    }

    String encode(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException invalid) {
            throw new IllegalStateException("Could not encode host inventory", invalid);
        }
    }

    private List<HostInventoryProbe.Section> decodeSections(String value) {
        try {
            return json.readValue(value, SECTIONS);
        } catch (JsonProcessingException invalid) {
            throw new IllegalStateException("Could not read host inventory snapshot", invalid);
        }
    }

    static LocalDateTime now() { return LocalDateTime.now().truncatedTo(ChronoUnit.MICROS); }

    static Instant instant(LocalDateTime time) {
        return StorageTime.instant(time);
    }

    static LocalDateTime time(ResultSet rs, String field) throws SQLException {
        return rs.getObject(field, LocalDateTime.class);
    }

    private static RunRecord mapRun(ResultSet rs, int row) throws SQLException {
        return new RunRecord(rs.getLong("id"), rs.getString("agent_id"), rs.getLong("generation"),
                rs.getLong("actor_id"), rs.getString("task_id"), rs.getString("job_id"), RunStatus.valueOf(rs.getString("status")),
                time(rs, "started_at"), time(rs, "deadline_at"));
    }

    private static BusinessException hostNotFound() { return new BusinessException(404, "HOST_NOT_FOUND"); }

    record Observation(long revision, Snapshot snapshot) {}

    record RunRecord(long id, String agentId, long generation, long actor, String taskId, String jobId, RunStatus status,
                     LocalDateTime started, LocalDateTime deadline) {}

    record Receipt(String evidenceRef, String source, String script, String interpreter, int timeoutSeconds,
                   int jobStatus, LocalDateTime jobFinished, String attemptId, String sendState, LocalDateTime sent,
                   LocalDateTime received, Integer resultStatus, Integer exitCode, String coverage, String output) {
        boolean exactProbe() {
            return HostInventoryProbe.EVIDENCE_REF.equals(evidenceRef) && "host_inventory".equals(source)
                    && HostInventoryProbe.SCRIPT.equals(script) && "shell".equals(interpreter)
                    && timeoutSeconds == HostInventoryProbe.TIMEOUT_SECONDS;
        }

        boolean timely(RunRecord run, LocalDateTime now) {
            return attemptId != null && !attemptId.isBlank() && sent != null && received != null && !sent.isBefore(run.started())
                    && !received.isBefore(sent) && !received.isAfter(run.deadline()) && !received.isAfter(now);
        }

        boolean successful() {
            return Integer.valueOf(2).equals(resultStatus) && Integer.valueOf(0).equals(exitCode)
                    && "COMPLETE".equals(coverage);
        }
    }
}
