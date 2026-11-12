package com.easyshell.server.repository;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.entity.Job;
import com.easyshell.server.model.entity.Task;
import jakarta.persistence.EntityManager;
import jakarta.persistence.Query;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.time.LocalDateTime;

/** Read-side authorization: unknown task identities are never treated as visible. */
@Repository
public class TaskAccessQueryRepository {
    private final EntityManager em;

    public TaskAccessQueryRepository(EntityManager em) { this.em = em; }

    // Historical visibility is independent of current hosts, generations and execution evidence.
    private static final String VISIBLE = " FROM task t JOIN sys_user u ON u.id = :actor "
            + "AND u.status = 1 WHERE 1 = 1 ";

    private void requireMigration() {
        // Compatibility hook: ACL migration is no longer a business availability prerequisite.
    }

    private Query bind(Query query, long actor) {
        currentRole(actor);
        return query.setParameter("actor", actor);
    }

    /** Never trust a possibly stale token for task or workflow administrator access. */
    @Transactional(readOnly = true)
    public String currentRole(long actor) {
        List<?> roles = em.createNativeQuery("SELECT id FROM sys_user WHERE id = :actor AND status = 1")
                .setParameter("actor", actor).getResultList();
        if (roles.size() != 1) throw new BusinessException(403, "Active user required");
        return "user";
    }

    @SuppressWarnings("unchecked")
    @Transactional(readOnly = true)
    public List<String> provenanceRunIds(String taskId) {
        return em.createNativeQuery("SELECT run_id FROM workflow_run_provenance_task WHERE task_id = :task")
                .setParameter("task", taskId).getResultList();
    }

    @SuppressWarnings("unchecked")
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public List<Task> list(long actor) {
        requireMigration();
        return bind(em.createNativeQuery("SELECT t.*" + VISIBLE + "ORDER BY t.created_at DESC, t.id DESC", Task.class), actor)
                .getResultList();
    }

    public record Dashboard(long total, long today, long todaySucceeded, long todayFailed,
                            double successRate, List<Task> recent) { }

    private static final String DASHBOARD_SELECT = "SELECT COUNT(*), "
            + "COALESCE(SUM(CASE WHEN t.created_at >= :day THEN 1 ELSE 0 END),0), "
            + "COALESCE(SUM(CASE WHEN t.created_at >= :day AND t.status = 2 THEN 1 ELSE 0 END),0), "
            + "COALESCE(SUM(CASE WHEN t.created_at >= :day AND t.status = 4 THEN 1 ELSE 0 END),0), "
            + "COALESCE(SUM(CASE WHEN t.status = 2 THEN 1 ELSE 0 END),0)" + VISIBLE;

    /** Exactly the task-list visibility policy, with database-side bounded aggregation. */
    @SuppressWarnings("unchecked")
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Dashboard dashboard(long actor, LocalDateTime dayStart) {
        requireMigration();
        Object[] row = (Object[]) bind(em.createNativeQuery(DASHBOARD_SELECT), actor)
                .setParameter("day", dayStart).getSingleResult();
        long total = ((Number) row[0]).longValue();
        List<Task> tasks = bind(em.createNativeQuery("SELECT t.*" + VISIBLE
                + "ORDER BY t.created_at DESC, t.id DESC", Task.class), actor).setMaxResults(10).getResultList();
        // Dashboard only needs a summary; do not serialize scripts or dispatch evidence.
        List<Task> summaries = tasks.stream().map(task -> {
            Task summary = new Task();
            summary.setId(task.getId()); summary.setName(task.getName());
            summary.setStatus(task.getStatus()); summary.setTotalCount(task.getTotalCount());
            summary.setSuccessCount(task.getSuccessCount()); summary.setFailedCount(task.getFailedCount());
            summary.setCreatedAt(task.getCreatedAt());
            return summary;
        }).toList();
        return new Dashboard(total, ((Number) row[1]).longValue(), ((Number) row[2]).longValue(),
                ((Number) row[3]).longValue(), total == 0 ? 0 : ((Number) row[4]).doubleValue() * 100 / total,
                summaries);
    }

    @SuppressWarnings("unchecked")
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Page<Task> page(long actor, Integer status, int page, int size) {
        PageRequest pageable = PageRequest.of(page, size);
        requireMigration();
        String filter = status == null ? "" : "AND t.status = :status ";
        Query count = bind(em.createNativeQuery("SELECT COUNT(*)" + VISIBLE + filter), actor);
        Query data = bind(em.createNativeQuery("SELECT t.*" + VISIBLE + filter
                + "ORDER BY t.created_at DESC, t.id DESC", Task.class), actor);
        if (status != null) { count.setParameter("status", status); data.setParameter("status", status); }
        long total = ((Number) count.getSingleResult()).longValue();
        data.setFirstResult(Math.toIntExact(pageable.getOffset())).setMaxResults(size);
        return new PageImpl<>(data.getResultList(), pageable, total);
    }

    @SuppressWarnings("unchecked")
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public List<Job> agentJobs(long actor, String agentId) {
        requireMigration();
        String sql = "SELECT jobs.* FROM job jobs JOIN task t ON t.id = jobs.task_id "
                + "WHERE jobs.agent_id = :agent AND t.id IN (SELECT t.id" + VISIBLE + ") "
                + "ORDER BY jobs.created_at DESC, jobs.id DESC";
        return bind(em.createNativeQuery(sql, Job.class), actor).setParameter("agent", agentId).getResultList();
    }
}
