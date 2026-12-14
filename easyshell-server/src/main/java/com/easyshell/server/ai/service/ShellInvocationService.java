package com.easyshell.server.ai.service;

import com.easyshell.server.ai.model.vo.AiChatSegmentVO;
import com.easyshell.server.ai.ops.AiOpsCollectorApprovals;
import com.easyshell.server.ai.security.AiSessionAccess;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.easyshell.server.ai.tool.scope.ServerToolInvocation;
import com.easyshell.server.model.dto.DispatchProvenance;
import com.easyshell.server.model.dto.DispatchSource;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Objects;

/** Durable call identity, with approval and execution facts projected from their owning tables. */
@Service
public class ShellInvocationService {
    private static final int PREVIEW_LENGTH = 256;
    private static final int RECENT_LIMIT = 100;

    private final JdbcTemplate jdbc;
    private final AiSessionAccess sessions;
    private final ObjectMapper json;
    private final SensitiveDataFilter filter;

    public ShellInvocationService(JdbcTemplate jdbc, AiSessionAccess sessions, ObjectMapper json,
                                  SensitiveDataFilter filter) {
        this.jdbc = jdbc;
        this.sessions = sessions;
        this.json = json;
        this.filter = filter;
    }

    public static boolean isShellTool(String toolName) {
        return "executeScript".equals(toolName) || "createTask".equals(toolName)
                || "createAndRunTask".equals(toolName) || "proposeOpsRepair".equals(toolName)
                || "reuseOpsRepair".equals(toolName) || "createOpsRule".equals(toolName)
                || "updateOpsRule".equals(toolName);
    }

    public void recordCall(AiToolContext context, String runId, String invocationId, String toolName, String arguments) {
        if (!isShellTool(toolName) || context == null || runId == null || runId.isBlank()) return;
        jdbc.update("""
                INSERT INTO ai_chat_shell_invocation
                  (invocation_id,session_id,actor_user_id,origin_run_id,tool_name,command_preview)
                VALUES (?,?,?,?,?,?)
                """, invocationId, context.sessionId(), context.userId(), runId, toolName, commandPreview(arguments));
    }

    private String commandPreview(String arguments) {
        if (arguments == null) return "";
        try {
            var args = json.readTree(arguments);
            if (args == null) return "";
            var script = args.path("scriptContent");
            if (!script.isTextual()) script = args.path("rule").path("scriptContent");
            if (!script.isTextual()) return "";
            // Mask before truncating so a preview boundary cannot cut a credential's context.
            String masked = filter.filter(script.textValue());
            if (masked.length() <= PREVIEW_LENGTH) return masked;
            int end = PREVIEW_LENGTH - 1;
            if (Character.isHighSurrogate(masked.charAt(end - 1))) end--;
            return masked.substring(0, end) + "…";
        } catch (JsonProcessingException invalidArguments) {
            return "";
        }
    }

    /**
     * Called inside the task/approval creation transaction, after provenance has been qualified.
     * With no tracked chat invocation (HTTP, workflow, old callers) this is a no-op.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void bindTask(DispatchProvenance provenance, Long actor, String taskId, boolean approval) {
        ServerToolInvocation.Identity invocation = ServerToolInvocation.current();
        DispatchSource source = provenance.source();
        if (invocation == null || invocation.context() == null || !isShellTool(invocation.toolName())
                || source == null || source.type() != DispatchSource.Type.CHAT_SESSION) return;
        AiToolContext context = invocation.context();
        if (!Objects.equals(context.userId(), actor) || !Objects.equals(provenance.actorUserId(), actor)
                || !context.sessionId().equals(source.id())) {
            throw new IllegalStateException("Shell invocation dispatch source mismatch");
        }
        String column = approval ? "approval_task_id" : "dispatched_task_id";
        int updated = jdbc.update("UPDATE ai_chat_shell_invocation SET " + column + "=? "
                        + "WHERE invocation_id=? AND session_id=? AND actor_user_id=? AND tool_name=? "
                        + "AND approval_task_id IS NULL AND dispatched_task_id IS NULL",
                taskId, invocation.id(), source.id(), actor, invocation.toolName());
        if (updated != 1) {
            throw new IllegalStateException("Shell invocation already bound or missing");
        }
    }

    /** Exact segment-to-message association, including assistant messages sealed mid-run by steer. */
    public void bindAssistantMessage(String sessionId, Long messageId, List<AiChatSegmentVO> segments) {
        for (AiChatSegmentVO segment : segments) {
            if ("tool".equals(segment.getKind()) && isShellTool(segment.getToolName())
                    && segment.getToolCallId() != null) {
                jdbc.update("""
                        UPDATE ai_chat_shell_invocation SET assistant_message_id=?
                         WHERE session_id=? AND invocation_id=? AND assistant_message_id IS NULL
                        """, messageId, sessionId, segment.getToolCallId());
            }
        }
    }

    public String approvalTaskId(AiToolContext context, String invocationId) {
        return jdbc.query("""
                SELECT approval_task_id FROM ai_chat_shell_invocation
                 WHERE invocation_id=? AND session_id=? AND actor_user_id=? AND approval_task_id IS NOT NULL
                """, (rs, row) -> rs.getString(1), invocationId, context.sessionId(), context.userId())
                .stream().findFirst().orElse(null);
    }

    public LocalDateTime approvalExpiry(AiToolContext context, String invocationId, String approvalTaskId) {
        return jdbc.query("""
                SELECT c.expires_at FROM ai_chat_shell_invocation i
                  JOIN dispatch_confirmation c ON c.pending_task_id=i.approval_task_id
                                              AND c.submitted_by=i.actor_user_id
                 WHERE i.invocation_id=? AND i.session_id=? AND i.actor_user_id=? AND i.approval_task_id=?
                """, (rs, row) -> rs.getObject(1, LocalDateTime.class), invocationId, context.sessionId(),
                context.userId(), approvalTaskId).stream().findFirst().orElse(null);
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record InvocationView(String invocationId, String originRunId, Long assistantMessageId,
                                 String toolName, String command, String approvalTaskId, String dispatchedTaskId,
                                 String approvalStatus, String executionStatus, boolean receiptAvailable,
                                 String createdAt) { }

    public List<InvocationView> list(String sessionId, Long actor) {
        sessions.requireReadable(sessionId, actor);
        return jdbc.query("""
                SELECT i.invocation_id,i.origin_run_id,m.id AS assistant_message_id,i.tool_name,i.command_preview,
                       i.approval_task_id,COALESCE(c.dispatched_task_id,i.dispatched_task_id) AS dispatched_task_id,
                       c.status AS approval_status,c.source AS approval_source,t.status AS task_status,i.created_at,
                       (r.finished=FALSE AND i.approval_task_id IS NULL
                                         AND i.dispatched_task_id IS NULL) AS origin_pending,
                       EXISTS (SELECT 1 FROM job j JOIN job_send_attempt s ON s.job_id=j.id
                                  AND s.task_id=j.task_id AND s.agent_id=j.agent_id
                                  AND s.generation=j.target_generation
                                WHERE j.task_id=t.id AND s.state='RESULT') AS receipt_available
                   FROM (SELECT * FROM ai_chat_shell_invocation
                         WHERE session_id=? AND actor_user_id=?
                           AND (tool_name NOT IN ('createOpsRule','updateOpsRule') OR approval_task_id IS NOT NULL)
                         ORDER BY created_at DESC,invocation_id DESC LIMIT ?) i
                  LEFT JOIN ai_chat_run_snapshot r ON r.run_id=i.origin_run_id AND r.session_id=i.session_id
                  LEFT JOIN ai_chat_message m ON m.id=i.assistant_message_id AND m.session_id=i.session_id
                  LEFT JOIN dispatch_confirmation c ON c.pending_task_id=i.approval_task_id
                                                    AND c.submitted_by=i.actor_user_id
                  LEFT JOIN task t ON t.id=COALESCE(c.dispatched_task_id,i.dispatched_task_id)
                                  AND t.created_by=i.actor_user_id
                 ORDER BY i.created_at,i.invocation_id
                """, (rs, row) -> {
            String approvalStatus = rs.getString("approval_status");
            return new InvocationView(rs.getString("invocation_id"), rs.getString("origin_run_id"),
                    rs.getObject("assistant_message_id", Long.class), rs.getString("tool_name"),
                    rs.getString("command_preview"), rs.getString("approval_task_id"),
                    rs.getString("dispatched_task_id"), approvalStatus,
                    AiOpsCollectorApprovals.SOURCE.equals(rs.getString("approval_source")) && "approved".equals(approvalStatus)
                            ? "APPROVED" : executionStatus(approvalStatus, rs.getObject("task_status", Integer.class),
                                rs.getBoolean("origin_pending")),
                    rs.getBoolean("receipt_available"),
                    ChatTimestamps.toOffsetIso(rs.getObject("created_at", LocalDateTime.class)));
        }, sessionId, actor, RECENT_LIMIT);
    }

    private static String executionStatus(String approvalStatus, Integer taskStatus, boolean originPending) {
        if ("pending".equals(approvalStatus)) return "PENDING_CONFIRMATION";
        if ("rejected".equals(approvalStatus)) return "REJECTED";
        if ("expired".equals(approvalStatus)) return "EXPIRED";
        if (taskStatus == null) return originPending ? "PENDING" : "UNKNOWN";
        return switch (taskStatus) {
            case 0 -> "PENDING";
            case 1 -> "RUNNING";
            case 2 -> "SUCCESS";
            case 3 -> "PARTIAL";
            case 4 -> "FAILED";
            case 5 -> "CANCELLED";
            default -> "UNKNOWN";
        };
    }
}
