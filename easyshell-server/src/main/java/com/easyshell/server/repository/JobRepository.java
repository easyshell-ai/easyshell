package com.easyshell.server.repository;

import com.easyshell.server.model.entity.Job;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

@Repository
public interface JobRepository extends JpaRepository<Job, String> {

    List<Job> findByTaskId(String taskId);

    List<Job> findByTaskIdAndStatus(String taskId, Integer status);

    boolean existsByTaskIdAndStatus(String taskId, Integer status);

    boolean existsByIdAndTaskId(String id, String taskId);

    interface LogRoute {
        String getTaskId();
        String getAgentId();
    }

    @Query("select j.taskId as taskId, j.agentId as agentId from Job j where j.id = :id")
    Optional<LogRoute> findLogRouteById(@Param("id") String id);

    List<Job> findByAgentId(String agentId);

    List<Job> findByAgentIdAndStatus(String agentId, Integer status);

    long countByTaskIdAndStatus(String taskId, Integer status);

    Page<Job> findByAgentId(String agentId, Pageable pageable);

    List<Job> findByStatus(Integer status);

    /**
     * Running jobs whose task timeout has elapsed. Returns ids only so the scan never loads
     * MEDIUMTEXT output; TaskServiceImpl sends each candidate through sendLedger.unknown,
     * which re-checks row state under lock.
     */
    @Query(value = "SELECT j.id FROM job j JOIN task t ON t.id = j.task_id "
            + "WHERE j.status = 1 AND j.started_at IS NOT NULL "
            + "AND j.started_at < TIMESTAMPADD(SECOND, -COALESCE(t.timeout_seconds, 3600), CURRENT_TIMESTAMP(6))",
            nativeQuery = true)
    List<String> findTimedOutJobIds();

    /**
     * Write the job's terminal status, exitCode, output, and finishedAt atomically.
     *
     * <p>The status &lt; 2 predicate ensures only one concurrent result can finish
     * the job. The loser skips further work so TaskServiceImpl increments success or
     * failure exactly once per finished job.</p>
     *
     * @return 1 if this update finished the job; 0 if it does not exist or was already terminal
     */
    @Modifying(flushAutomatically = true)
    @Query("update Job j set j.status = :status, j.exitCode = :exitCode, j.output = :output, " +
            "j.finishedAt = :finishedAt where j.id = :id and j.status < 2")
    int finalizeJobAtomically(@Param("id") String jobId,
                              @Param("status") int status,
                              @Param("exitCode") Integer exitCode,
                              @Param("output") String output,
                              @Param("finishedAt") LocalDateTime finishedAt);

    @Modifying
    @Query(value = "UPDATE job SET status = :status, output = :output, finished_at = :finishedAt"
            + " WHERE id = :id AND status = 0"
            + " AND NOT EXISTS (SELECT 1 FROM job_send_attempt WHERE job_id = :id)", nativeQuery = true)
    int failUnclaimedDispatch(@Param("id") String jobId, @Param("status") int status,
                              @Param("output") String output,
                              @Param("finishedAt") LocalDateTime finishedAt);

    /** Only authoritative evidence from the persisted sending connection may resolve UNKNOWN. */
    @Modifying(flushAutomatically = true)
    @Query("update Job j set j.status = :status, j.exitCode = :exitCode, j.output = :output, " +
            "j.resultPayload = :resultPayload, " +
            "j.finishedAt = :finishedAt where j.id = :id and j.status in (1, 6)")
    int resolveSentJobAtomically(@Param("id") String jobId, @Param("status") int status,
                                @Param("exitCode") Integer exitCode, @Param("output") String output,
                                @Param("resultPayload") String resultPayload,
                                @Param("finishedAt") LocalDateTime finishedAt);

    /**
     * Append a job log line atomically.
     *
     * <p>One UPDATE reads, concatenates, truncates, and writes under the row lock.
     * An application-side read-modify-write would lose concurrent lines, particularly
     * because the old code had no transaction boundary.</p>
     *
     * <p>Keep only the last maxOutputLength characters so output fits its MEDIUMTEXT
     * column (about 16 MB in MySQL). Preserve the original behavior of omitting a
     * newline on the first line. RIGHT, CONCAT, and COALESCE work in MySQL and H2
     * in MySQL mode.</p>
     *
     * @param newline separator omitted when output is empty
     * @param maxOutputLength maximum characters kept in output
     * @return 1 if appended; 0 if the job is absent or already terminal
     */
    @Modifying
    @Query("update Job j set j.output = function('right', " +
            "concat(concat(coalesce(j.output, ''), " +
            "case when j.output is null or j.output = '' then '' else :newline end), :line), " +
            ":maxOutputLength) where j.id = :id and j.status in (0, 1, 6)")
    int appendOutputAtomically(@Param("id") String jobId,
                               @Param("line") String logLine,
                               @Param("newline") String newline,
                               @Param("maxOutputLength") int maxOutputLength);
}
