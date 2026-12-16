package com.easyshell.server.ai.activity;

import com.easyshell.server.model.dto.DispatchSource;
import com.easyshell.server.model.dto.TaskTargetSnapshot.Target;
import com.easyshell.server.service.DispatchProvenanceCodec;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

import static com.easyshell.server.ai.activity.SecurityReader.*;

/** Bounded counterpart to HostSecurityEvidence. Never fetch job output or a confirmation payload. */
final class SecurityScanEvidence {
    private static final int MAX_TARGETS = 50;
    private final NamedParameterJdbcTemplate sql;
    private final DispatchProvenanceCodec codec;

    SecurityScanEvidence(NamedParameterJdbcTemplate sql, DispatchProvenanceCodec codec) {
        this.sql = sql;
        this.codec = codec;
    }

    private record Binding(String task, int count, Set<Target> allowed, Map<String, Object> view) {}
    private record Send(String task, Target target, String state, boolean success, String receivedAt) {}

    void add(long id, Map<String, Object> item, Map<String, String> missing) {
        var params = Map.of("id", id, "limit", RELATED + 1, "targets", MAX_TARGETS + 1);
        var targets = new LinkedHashMap<Target, Map<String, Object>>();
        sql.query("""
                SELECT agent_id,generation,state FROM host_security_scan_target
                 WHERE scan_id=:id ORDER BY agent_id LIMIT :targets
                """, params, row -> {
            var target = target(row);
            if (target == null) {
                missing.put("targets", "INVALID_IDENTITY");
                return;
            }
            var view = new LinkedHashMap<String, Object>();
            String host = hostLabel(target.agentId());
            if (host == null) missing.put("hostId", "UNAVAILABLE");
            view.put("hostId", host);
            view.put("generation", target.generation());
            view.put("state", code(row.getString("state"), SecurityScanReader.STATES));
            targets.put(target, view);
        });
        if (targets.isEmpty() || targets.size() > MAX_TARGETS || missing.containsKey("targets")) {
            missing.putIfAbsent("targets", targets.isEmpty() ? "NOT_RECORDED" : "LIMIT_REACHED");
            item.put("targetCount", null);
            item.put("targetsWithSuccessfulReceipt", null);
            return;
        }
        item.put("targetCount", targets.size());
        var bindings = sql.query("""
                SELECT e.pending_confirmation,c.created_at,d.status decision,d.decided_at,d.decided_by,
                       d.consumed_at,s.actor_user_id,s.ai_session_id,t.id task_id,h.target_count,h.completed,
                       CASE WHEN CHAR_LENGTH(t.provenance_json)<=131072 THEN t.provenance_json END proof
                  FROM host_security_dispatch_evidence e
                  JOIN host_security_scan s ON s.id=e.scan_id AND s.actor_user_id=e.actor_user_id
                       AND CAST(s.ai_session_id AS BINARY(256))=CAST(e.session_id AS BINARY(256))
                  JOIN ai_resource_tool_call c ON c.invocation_id=e.invocation_id AND c.state='SUCCEEDED'
                       AND CAST(c.invocation_id AS BINARY(512))=CAST(e.invocation_id AS BINARY(512))
                  LEFT JOIN dispatch_confirmation d ON e.pending_confirmation=TRUE
                       AND d.pending_task_id=e.task_id AND d.submitted_by=e.actor_user_id
                  LEFT JOIN task t ON t.created_by=e.actor_user_id AND t.script_type='shell' AND t.id=
                       CASE WHEN e.pending_confirmation=FALSE THEN e.task_id
                            WHEN d.status='approved' AND d.consumed_at IS NOT NULL THEN d.dispatched_task_id END
                  LEFT JOIN task_target_snapshot h ON h.task_id=t.id
                 WHERE e.scan_id=:id ORDER BY c.created_at DESC,e.invocation_id DESC LIMIT :limit
                """, params, (row, n) -> n < RELATED ? binding(row, missing) : null);
        if (bindings.size() > RELATED) {
            missing.put("dispatches", "LIMIT_REACHED");
            bindings = bindings.subList(0, RELATED);
        }
        var tasks = bindings.stream().map(Binding::task).filter(Objects::nonNull).collect(Collectors.toSet());
        var sends = sends(tasks);
        var seen = new HashSet<String>();
        var checked = new HashSet<Target>();
        for (var binding : bindings) {
            if (binding.task == null || !seen.add(binding.task)) continue;
            var batch = sends.getOrDefault(binding.task, List.of());
            // A single foreign target invalidates the whole task, even if a different job succeeded.
            if (batch.size() != binding.count || batch.stream().anyMatch(send ->
                    !targets.containsKey(send.target) || !binding.allowed.contains(send.target))) {
                missing.put("dispatchEvidence", "TARGET_MISMATCH");
                continue;
            }
            binding.view.put("targetCount", batch.size());
            binding.view.put("sendAttempts", batch.stream().filter(send -> send.state != null).count());
            binding.view.put("unknownSends", batch.stream().filter(send -> "UNKNOWN".equals(send.state)).count());
            binding.view.put("receipts", batch.stream().filter(send -> "RESULT".equals(send.state)).count());
            binding.view.put("successfulReceipts", batch.stream().filter(Send::success).count());
            for (var send : batch) {
                if (!send.success) continue;
                checked.add(send.target);
                var view = targets.get(send.target);
                view.put("successfulReceiptRecorded", true);
                view.putIfAbsent("receiptAt", send.receivedAt);
            }
        }
        if (targets.values().stream().anyMatch(view -> "COMPLETED".equals(view.get("state"))
                && !view.containsKey("successfulReceiptRecorded"))) {
            missing.putIfAbsent("dispatchEvidence", "RECEIPT_UNAVAILABLE");
        }
        // Receipt coverage is not a checklist percentage or proof of an absence of findings.
        boolean partial = missing.containsKey("dispatches") || missing.containsKey("dispatchEvidence");
        item.put("dispatches", bindings.stream().map(Binding::view).toList());
        item.put("targetsWithSuccessfulReceipt", partial ? null : checked.size());
        if (partial) item.put("minimumTargetsWithSuccessfulReceipt", checked.size());
        for (var view : targets.values()) view.putIfAbsent("successfulReceiptRecorded", partial ? null : false);
        item.put("targets", List.copyOf(targets.values()));
    }

    private static Target target(ResultSet row) throws SQLException {
        String host = row.getString("agent_id");
        long generation = row.getLong("generation");
        return host == null || host.isBlank() || host.length() > 64 || generation <= 0 ? null : new Target(host, generation);
    }

    private Binding binding(ResultSet row, Map<String, String> missing) throws SQLException {
        var view = new LinkedHashMap<String, Object>();
        boolean confirmation = row.getBoolean("pending_confirmation");
        view.put("invokedAt", time(row, "created_at"));
        view.put("approvalRequired", confirmation);
        if (confirmation) {
            approval(row, view);
            if (row.getString("decision") == null) missing.put("dispatchEvidence", "APPROVAL_UNAVAILABLE");
            if (!"approved".equals(row.getString("decision")) || row.getObject("consumed_at") == null) {
                return new Binding(null, 0, Set.of(), view);
            }
        }
        int count = row.getInt("target_count");
        if (row.getInt("completed") == 1 && count > 0 && count <= MAX_TARGETS) {
            try {
                var origin = codec.decode(row.getString("proof"));
                if (origin.resourceBound() && origin.source().type() == DispatchSource.Type.CHAT_SESSION
                        && origin.actorUserId() == row.getLong("actor_user_id")
                        && origin.sessionId().equals(row.getString("ai_session_id"))) {
                    return new Binding(row.getString("task_id"), count, Set.copyOf(origin.allowedTargets()), view);
                }
            } catch (IllegalArgumentException invalid) {
                // Unsupported or malformed provenance cannot authenticate a receipt.
            }
        }
        missing.put("dispatchEvidence", "BINDING_UNAVAILABLE");
        return new Binding(null, 0, Set.of(), view);
    }

    private Map<String, List<Send>> sends(Set<String> tasks) {
        if (tasks.isEmpty()) return Map.of();
        var rows = sql.query("""
                SELECT i.task_id,i.agent_id,i.generation,a.state,a.finished_at,
                       CASE WHEN j.status=2 AND j.exit_code=0 AND a.state='RESULT'
                                 AND a.result_status=2 AND a.result_exit_code=0 THEN 1 ELSE 0 END successful
                  FROM task_target_snapshot_item i
                  LEFT JOIN job j ON j.task_id=i.task_id AND j.agent_id=i.agent_id AND j.target_generation=i.generation
                       AND TRIM(j.id)<>'' AND CAST(j.agent_id AS BINARY(256))=CAST(i.agent_id AS BINARY(256))
                       AND NOT EXISTS (SELECT 1 FROM job other WHERE other.task_id=i.task_id
                                      AND other.agent_id=i.agent_id AND other.id<>j.id)
                  LEFT JOIN job_send_attempt a ON a.job_id=j.id AND a.task_id=i.task_id
                       AND a.agent_id=i.agent_id AND a.generation=i.generation
                 WHERE i.task_id IN (:tasks) ORDER BY i.task_id,i.agent_id LIMIT :bound
                """, Map.of("tasks", tasks, "bound", tasks.size() * MAX_TARGETS + 1),
                (row, n) -> new Send(row.getString("task_id"), target(row),
                        row.getString("state"), row.getBoolean("successful"), time(row, "finished_at")));
        if (rows.size() > tasks.size() * MAX_TARGETS) return Map.of();
        return rows.stream().collect(Collectors.groupingBy(Send::task));
    }
}
