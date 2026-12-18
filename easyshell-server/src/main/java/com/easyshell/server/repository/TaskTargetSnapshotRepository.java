package com.easyshell.server.repository;

import com.easyshell.server.model.dto.TaskTargetSnapshot;
import com.easyshell.server.model.dto.TaskTargetSnapshot.Target;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

@Repository
public class TaskTargetSnapshotRepository {
    private final JdbcTemplate jdbc;
    private final NamedParameterJdbcTemplate sql;

    public TaskTargetSnapshotRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
        this.sql = new NamedParameterJdbcTemplate(jdbc);
    }

    /**
     * Insert once, in the caller's transaction with task creation. Never retry by replacing
     * a snapshot. The caller must roll back the entire transaction on any failure.
     * Target generations must be obtained and protected against identity changes by the caller.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void create(TaskTargetSnapshot snapshot) {
        jdbc.update("INSERT INTO task_target_snapshot (task_id, target_count, completed) VALUES (?, ?, 0)",
                snapshot.taskId(), snapshot.targets().size());
        for (Target target : snapshot.targets()) {
            jdbc.update("INSERT INTO task_target_snapshot_item (task_id, agent_id, generation) VALUES (?, ?, ?)",
                    snapshot.taskId(), target.agentId(), target.generation());
        }
        if (jdbc.update("UPDATE task_target_snapshot SET completed = 1 WHERE task_id = ? AND completed = 0",
                snapshot.taskId()) != 1) throw new IllegalStateException("Snapshot completion failed");
    }

    /** One statement observes the header and all items together. Empty means unknown, not no targets. */
    public Optional<TaskTargetSnapshot> findComplete(String taskId) {
        if (taskId == null) return Optional.empty();
        return Optional.ofNullable(findAllComplete(Set.of(taskId)).get(taskId));
    }

    /** One caller-sized batch. Omit an entire snapshot if any item fails validation. */
    public Map<String, TaskTargetSnapshot> findAllComplete(Set<String> taskIds) {
        if (taskIds.isEmpty()) return Map.of();
        var grouped = new HashMap<String, List<Row>>();
        sql.query("""
                SELECT s.task_id, s.target_count, s.completed, i.task_id AS item_task_id, i.agent_id, i.generation
                  FROM task_target_snapshot s LEFT JOIN task_target_snapshot_item i ON i.task_id = s.task_id
                 WHERE s.task_id IN (:ids) ORDER BY s.task_id, i.agent_id
                """, Map.of("ids", taskIds), rs -> {
            String id = rs.getString("task_id");
            if (taskIds.contains(id)) {
                grouped.computeIfAbsent(id, ignored -> new ArrayList<>()).add(new Row(rs.getInt("target_count"),
                        rs.getInt("completed") == 1, rs.getString("item_task_id"),
                        rs.getString("agent_id"), rs.getLong("generation")));
            }
        });
        var result = new HashMap<String, TaskTargetSnapshot>();
        grouped.forEach((id, rows) -> complete(id, rows).ifPresent(snapshot -> result.put(id, snapshot)));
        return result;
    }

    private static Optional<TaskTargetSnapshot> complete(String taskId, List<Row> rows) {
        if (!rows.get(0).completed() || rows.size() != rows.get(0).count()
                || rows.stream().anyMatch(row -> !taskId.equals(row.itemTaskId()))) return Optional.empty();
        try {
            return Optional.of(new TaskTargetSnapshot(taskId,
                    rows.stream().map(row -> new Target(row.agentId(), row.generation())).toList()));
        } catch (IllegalArgumentException invalidIdentity) {
            return Optional.empty();
        }
    }

    private record Row(int count, boolean completed, String itemTaskId, String agentId, long generation) { }
}
