package com.easyshell.server.ai.tool.scope;

import com.easyshell.server.ai.resource.ResourceScope;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.dto.DispatchSource;
import com.easyshell.server.repository.TaskRepository;
import com.easyshell.server.service.DispatchProvenanceCodec;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** Authorizes a citation to an accepted Shell receipt; it never dispatches a task or exposes its output. */
@Component
public class SoftwareInventoryEvidence {
    private final TaskRepository tasks;
    private final DispatchProvenanceCodec provenance;
    private final JdbcTemplate jdbc;

    public SoftwareInventoryEvidence(TaskRepository tasks, DispatchProvenanceCodec provenance, JdbcTemplate jdbc) {
        this.tasks = tasks;
        this.provenance = provenance;
        this.jdbc = jdbc;
    }

    public void requireSuccessfulReceipt(AiToolContext context, ResourceScope.HostTarget target, String taskId) {
        if (taskId == null || taskId.isBlank() || taskId.length() > 64) throw invalid();
        var task = tasks.findById(taskId).orElseThrow(SoftwareInventoryEvidence::invalid);
        final com.easyshell.server.model.dto.DispatchProvenance proof;
        try {
            proof = provenance.decode(task.getProvenanceJson());
        } catch (RuntimeException invalid) {
            throw invalid();
        }
        if (!taskId.equals(task.getId()) || !context.userId().equals(task.getCreatedBy())
                || !Integer.valueOf(1).equals(task.getTotalCount()) || !proof.resourceBound()
                || !context.userId().equals(proof.actorUserId()) || !context.sessionId().equals(proof.sessionId())
                || proof.source().type() != DispatchSource.Type.CHAT_SESSION
                || !ResourceScopes.parentProofs(context.scope()).equals(proof.resourceProofs())) {
            throw invalid();
        }
        var receipts = jdbc.queryForList("""
                SELECT a.job_id FROM task_target_snapshot s
                JOIN task_target_snapshot_item i ON i.task_id=s.task_id
                JOIN job j ON j.task_id=s.task_id AND j.agent_id=i.agent_id AND j.target_generation=i.generation
                JOIN job_send_attempt a ON a.job_id=j.id AND a.agent_id=i.agent_id AND a.generation=i.generation
                     AND a.task_id=s.task_id
                WHERE s.task_id=? AND s.completed=1 AND s.target_count=1 AND i.agent_id=? AND i.generation=?
                  AND j.status=2 AND a.state='RESULT' AND a.result_status=2 AND a.result_exit_code=0
                  AND a.finished_at IS NOT NULL
                  AND a.result_output IS NOT NULL AND LENGTH(TRIM(a.result_output)) > 0
                  AND a.result_output NOT LIKE '[SYSTEM] Output exceeded limit%'
                  AND a.result_output NOT LIKE '[AGENT] Output exceeded limit%'
                  AND (a.auth_kind='BOUND' OR (a.auth_kind='LEGACY' AND j.bound_required=0))
                  AND NOT EXISTS (SELECT 1 FROM job other WHERE other.task_id=j.task_id AND other.id<>j.id)
                """, String.class, taskId, target.hostId(), target.generation());
        if (receipts.size() != 1) throw invalid();
    }

    private static BusinessException invalid() {
        return new BusinessException(409, "A successful Shell task receipt from this chat and host identity is required.");
    }
}
