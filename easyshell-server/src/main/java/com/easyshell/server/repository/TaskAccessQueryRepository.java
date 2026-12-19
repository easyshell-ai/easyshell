package com.easyshell.server.repository;

import com.easyshell.server.common.time.StorageTime.Day;
import com.easyshell.server.common.query.ListQuery;
import com.easyshell.server.model.entity.Job;
import com.easyshell.server.model.entity.Task;
import com.easyshell.server.model.vo.TaskDetailVO;
import jakarta.persistence.EntityManager;
import jakarta.persistence.Query;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** Read-side authorization: unknown task identities are never treated as visible. */
@Repository
public class TaskAccessQueryRepository {
    private final EntityManager em;
    private final JobRepository jobs;

    public TaskAccessQueryRepository(EntityManager em, JobRepository jobs) {
        this.em = em;
        this.jobs = jobs;
    }

    // Approval retains the placeholder under its own ID and dispatches a separate task.
    public static final String EXECUTION = """
            t.status<>6 AND NOT EXISTS (SELECT 1 FROM dispatch_confirmation pending WHERE pending.pending_task_id=t.id)
            """;

    // Execution history is shared independently of current hosts and generations.
    private static final String ACCESS = " JOIN sys_user u ON u.id = :actor "
            + "AND u.status = 1 WHERE (t.created_by = u.id OR (" + EXECUTION + ")) ";
    private static final String VISIBLE = " FROM task t" + ACCESS;

    /**
     * The VISIBLE clause already joins an active {@code sys_user}, so a disabled account yields
     * no rows here. The controller resolves and validates the current user once beforehand.
     */
    private Query bind(Query query, long actor) {
        return query.setParameter("actor", actor);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Optional<TaskDetailVO> detail(long actor, String taskId) {
        Task task = (Task) bind(em.createNativeQuery("SELECT t.*" + VISIBLE + "AND t.id = :task", Task.class), actor)
                .setParameter("task", taskId).getSingleResultOrNull();
        if (task == null || !task.getId().equals(taskId)) return Optional.empty();
        return Optional.of(new TaskDetailVO(task, jobs.findByTaskId(task.getId()), null));
    }

    /** Poll without fetching scripts or job output. Missing access must not release a prior snapshot. */
    @Transactional(readOnly = true)
    public boolean running(long actor, String taskId) {
        var row = (Object[]) bind(em.createNativeQuery("SELECT t.id,t.status,t.finished_at" + VISIBLE
                + "AND t.id = :task"), actor).setParameter("task", taskId).getSingleResultOrNull();
        if (row == null || !taskId.equals(row[0])) throw new java.util.NoSuchElementException();
        return inFlight((Number) row[1], row[2] != null);
    }

    public static boolean inFlight(Number status, boolean finished) {
        return !finished && status != null && (status.intValue() == 0 || status.intValue() == 1);
    }

    @SuppressWarnings("unchecked")
    @Transactional(readOnly = true)
    public List<String> provenanceRunIds(String taskId) {
        return em.createNativeQuery("SELECT run_id FROM workflow_run_provenance_task WHERE task_id = :task")
                .setParameter("task", taskId).getResultList();
    }

    public record Dashboard(long total, long today, long todaySucceeded, long todayFailed,
                            double successRate, List<Task> recent) { }

    private static final String DASHBOARD_SELECT = "SELECT COUNT(*), "
            + "COALESCE(SUM(CASE WHEN t.created_at >= :day AND t.created_at < :end THEN 1 ELSE 0 END),0), "
            + "COALESCE(SUM(CASE WHEN t.created_at >= :day AND t.created_at < :end AND t.status = 2 THEN 1 ELSE 0 END),0), "
            + "COALESCE(SUM(CASE WHEN t.created_at >= :day AND t.created_at < :end AND t.status = 4 THEN 1 ELSE 0 END),0), "
            + "COALESCE(SUM(CASE WHEN t.status = 2 THEN 1 ELSE 0 END),0)" + VISIBLE;

    /** Exactly the task-list visibility policy, with database-side bounded aggregation. */
    @SuppressWarnings("unchecked")
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Dashboard dashboard(long actor, Day day) {
        Object[] row = (Object[]) bind(em.createNativeQuery(DASHBOARD_SELECT), actor)
                .setParameter("day", day.start()).setParameter("end", day.end()).getSingleResult();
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

    public record TaskStats(long total, long pending, long running, long success, long partial,
                            long failed, long cancelled, long pendingApproval, long unknown,
                            long today, double successRate) { }

    /** Same visibility boundary as the task list, aggregated in the database. */
    @SuppressWarnings("unchecked")
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public TaskStats stats(long actor, Day day) {
        Object[] row = (Object[]) bind(em.createNativeQuery(
                "SELECT COUNT(*), "
                + "COALESCE(SUM(CASE WHEN t.status = 0 THEN 1 ELSE 0 END),0), "
                + "COALESCE(SUM(CASE WHEN t.status = 1 THEN 1 ELSE 0 END),0), "
                + "COALESCE(SUM(CASE WHEN t.status = 2 THEN 1 ELSE 0 END),0), "
                + "COALESCE(SUM(CASE WHEN t.status = 3 THEN 1 ELSE 0 END),0), "
                + "COALESCE(SUM(CASE WHEN t.status = 4 THEN 1 ELSE 0 END),0), "
                + "COALESCE(SUM(CASE WHEN t.status = 5 THEN 1 ELSE 0 END),0), "
                + "COALESCE(SUM(CASE WHEN t.status = 6 THEN 1 ELSE 0 END),0), "
                + "COALESCE(SUM(CASE WHEN t.status = 7 THEN 1 ELSE 0 END),0), "
                + "COALESCE(SUM(CASE WHEN t.created_at >= :day AND t.created_at < :end THEN 1 ELSE 0 END),0)"
                + VISIBLE), actor).setParameter("day", day.start()).setParameter("end", day.end()).getSingleResult();
        long total = ((Number) row[0]).longValue();
        long success = ((Number) row[3]).longValue();
        long failed = ((Number) row[5]).longValue();
        long terminal = success + failed + ((Number) row[4]).longValue() + ((Number) row[6]).longValue();
        return new TaskStats(total, ((Number) row[1]).longValue(), ((Number) row[2]).longValue(),
                success, ((Number) row[4]).longValue(), failed, ((Number) row[6]).longValue(),
                ((Number) row[7]).longValue(), ((Number) row[8]).longValue(),
                ((Number) row[9]).longValue(), terminal == 0 ? 0 : success * 100.0 / terminal);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Page<Task> page(long actor, Integer status, int page, int size) {
        return page(actor, status, null, null, null, null, null, page, size);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Page<Task> page(long actor, Integer status, String query, String source,
                           String riskLevel, LocalDateTime from, LocalDateTime to,
                           int page, int size) {
        return page(actor, status, query, source, riskLevel, from, to, page, size, ListQuery.EMPTY);
    }

    @SuppressWarnings("unchecked")
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Page<Task> page(long actor, Integer status, String query, String source,
                           String riskLevel, LocalDateTime from, LocalDateTime to,
                           int page, int size, ListQuery grid) {
        PageRequest pageable = PageRequest.of(page, size);
        StringBuilder filter = new StringBuilder();
        Map<String, Object> params = new HashMap<>();
        if (status != null) { filter.append("AND t.status = :status "); params.put("status", status); }
        String term = query == null ? null : query.trim();
        if (term != null && !term.isEmpty()) {
            filter.append("AND (LOWER(t.name) LIKE :query OR LOWER(t.id) LIKE :query) ");
            params.put("query", "%" + term.toLowerCase() + "%");
        }
        String sourceFilter = source == null ? null : source.trim();
        if (sourceFilter != null && !sourceFilter.isEmpty()) {
            filter.append("AND t.source = :source "); params.put("source", sourceFilter);
        }
        String riskFilter = riskLevel == null ? null : riskLevel.trim().toUpperCase();
        if (riskFilter != null && !riskFilter.isEmpty()) {
            filter.append("AND t.risk_level = :risk "); params.put("risk", riskFilter);
        }
        if (from != null) { filter.append("AND t.created_at >= :from "); params.put("from", from); }
        if (to != null) { filter.append("AND t.created_at < :to "); params.put("to", to); }
        filter.append(grid.where());
        params.putAll(grid.values());
        Query count = bind(em.createNativeQuery("SELECT COUNT(*)" + VISIBLE + filter), actor);
        Query data = bind(em.createNativeQuery("SELECT t.*" + VISIBLE + filter
                + " ORDER BY " + (grid.order().isEmpty() ? "t.created_at DESC," : grid.order()) + " t.id DESC", Task.class), actor);
        params.forEach((name, value) -> { count.setParameter(name, value); data.setParameter(name, value); });
        long total = ((Number) count.getSingleResult()).longValue();
        if (total == 0) return Page.empty(pageable);
        data.setFirstResult(Math.toIntExact(pageable.getOffset())).setMaxResults(size);
        return new PageImpl<>(data.getResultList(), pageable, total);
    }

    @SuppressWarnings("unchecked")
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public List<Job> agentJobs(long actor, String agentId) {
        String sql = "SELECT jobs.* FROM job jobs JOIN task t ON t.id = jobs.task_id" + ACCESS
                + "AND jobs.agent_id = :agent "
                + "ORDER BY jobs.created_at DESC, jobs.id DESC";
        return bind(em.createNativeQuery(sql, Job.class), actor).setParameter("agent", agentId).getResultList();
    }
}
