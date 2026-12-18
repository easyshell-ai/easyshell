package com.easyshell.server.ai.service;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.repository.TaskAccessQueryRepository;
import com.easyshell.server.repository.TaskRepository;
import com.easyshell.server.repository.TaskTargetSnapshotRepository;
import com.easyshell.server.repository.WorkflowNodeRunRepository;
import com.easyshell.server.service.HostAclService;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/** Compatibility check for legacy task status. Never load a job body to authorize it. */
@Service
@RequiredArgsConstructor
public class DetectionResultAccess {
    private static final String LEGACY_SHA256 = "4aa304d0eceb6ccc94207731a2e625a02e7a151fbe9963c2c872e3222f9d294a";

    private final TaskRepository tasks;
    private final TaskTargetSnapshotRepository snapshots;
    private final JdbcTemplate jdbc;
    private final WorkflowNodeRunRepository workflowNodes;
    private final TaskAccessQueryRepository taskAccess;
    private final HostAclService acl;

    @Transactional(propagation = Propagation.MANDATORY, readOnly = true)
    public int requireJobStatus(Long actor, String taskId, String agentId) {
        if (actor == null || actor <= 0 || taskId == null || taskId.isBlank() || agentId == null) throw denied();
        var task = tasks.findById(taskId).orElseThrow(DetectionResultAccess::denied);
        if (!taskId.equals(task.getId()) || !actor.equals(task.getCreatedBy())
                || !("user".equals(task.getSource()) || "ai_detect".equals(task.getSource()))
                || !matchesLegacyFingerprint(task.getScriptContent())
                || !Integer.valueOf(1).equals(task.getTotalCount())
                || !workflowNodes.findByTaskId(taskId).isEmpty()
                || !taskAccess.provenanceRunIds(taskId).isEmpty()) throw denied();
        var snapshot = snapshots.findComplete(taskId).orElseThrow(DetectionResultAccess::denied);
        if (!taskId.equals(snapshot.taskId()) || snapshot.targets().size() != 1) throw denied();
        var target = snapshot.targets().get(0);
        if (!agentId.equals(target.agentId()) || !acl.isActiveGeneration(actor, agentId, target.generation())) throw denied();
        var statuses = jdbc.queryForList("""
                SELECT status FROM job j WHERE j.task_id=? AND j.agent_id=? AND j.target_generation=?
                  AND NOT EXISTS (SELECT 1 FROM job other WHERE other.task_id=j.task_id AND other.id<>j.id)
                """, Integer.class, taskId, agentId, target.generation());
        if (statuses.size() != 1) throw denied();
        return statuses.get(0);
    }

    private static boolean matchesLegacyFingerprint(String content) {
        if (content == null) return false;
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(content.getBytes(StandardCharsets.UTF_8));
            return LEGACY_SHA256.equals(HexFormat.of().formatHex(digest));
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException("SHA-256 unavailable", unavailable);
        }
    }

    private static BusinessException denied() {
        return BusinessException.coded(403, "INVENTORY_TASK_DENIED");
    }
}
