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
     * 原子写 job 终态（status/exitCode/output/finishedAt 一把更新）。
     * <p>
     * status &lt; 2 作为竞争条件：同一 job 被并发回传两次结果时，只有第一个线程能改写
     * 该行，后到的线程按返回值判定放弃。这样 TaskServiceImpl 的计数累加可以与 job 的
     * 终态化严格一一对应，不会把同一个 job 重复计进 success/failed。
     * </p>
     *
     * @return 1 = 本线程完成了终态化；0 = job 不存在或已被其他线程置为终态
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
     * 原子追加一行 job 日志。
     * <p>
     * 为什么用 UPDATE 而不是"查出 output 拼接后再 save"：后者是读-改-写，
     * 同一 job 的并发日志行会互相覆盖丢失（且旧代码还没有事务边界）。
     * 这里把"读旧值 + 拼接 + 截断 + 写回"压成数据库内部的一条 UPDATE，
     * 由行锁串行化，每一行日志都能落库。
     * </p>
     * <p>
     * 长度上限：output 列是 MEDIUMTEXT（MySQL 约 16MB），拼接结果超过 maxOutputLength
     * 个字符时只保留尾部，保证永远不会把列写溢出；首行不补换行，保持旧行为。
     * RIGHT/CONCAT/COALESCE 在 MySQL 与 H2（测试库 MODE=MySQL）下均可用。
     * </p>
     *
     * @param newline            换行符（首行输出为空时不会拼接它）
     * @param maxOutputLength     output 列保留的最大字符数
     * @return 1 = 已追加；0 = job 不存在或已经终态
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
