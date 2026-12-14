package com.easyshell.server.monitor.service;

import com.easyshell.server.model.dto.TaskTargetSnapshot;
import com.easyshell.server.service.DispatchEvidenceVerifier;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.List;

/** Rechecks the same stored probe revision within the socket-send claim transaction. */
@Component
@RequiredArgsConstructor
public class MonitorDispatchGuard {
    private final JdbcTemplate jdbc;
    private final MonitorProbeEvidenceVerifier evidence;

    public void bind(String taskId, String evidenceRef) {
        jdbc.update("INSERT INTO monitor_probe_dispatch (task_id,evidence_ref) VALUES (?,?)", taskId, evidenceRef);
    }

    public boolean allowSend(String taskId, String agentId, long generation) {
        List<Dispatch> bindings = jdbc.query("""
                SELECT d.evidence_ref,t.script_content,t.created_by,t.timeout_seconds,t.script_type
                FROM monitor_probe_dispatch d JOIN task t ON t.id=d.task_id WHERE d.task_id=?
                """, (rs, row) -> new Dispatch(rs.getString("evidence_ref"), rs.getString("script_content"),
                rs.getLong("created_by"), rs.getInt("timeout_seconds"), rs.getString("script_type")), taskId);
        if (bindings.isEmpty()) return true;
        Dispatch binding = bindings.get(0);
        var context = new DispatchEvidenceVerifier.DispatchContext(binding.script(), binding.actorId(),
                List.of(new TaskTargetSnapshot.Target(agentId, generation)), binding.timeout(), taskId, binding.type());
        return evidence.verifyAtSend(binding.ref(), context) != null;
    }

    private record Dispatch(String ref, String script, long actorId, int timeout, String type) {}
}
