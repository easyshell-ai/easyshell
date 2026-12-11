package com.easyshell.server.workflow.node;

import com.easyshell.server.model.entity.WorkflowApproval;
import com.easyshell.server.workflow.approval.WorkflowApprovalStore;
import com.easyshell.server.workflow.approval.WorkflowApprovalSuspensionService;
import com.easyshell.server.workflow.engine.NodeContext;
import com.easyshell.server.workflow.engine.NodeExecutor;
import com.easyshell.server.workflow.engine.NodeFailedException;
import com.easyshell.server.workflow.engine.NodeOutcome;
import com.easyshell.server.workflow.expression.ExpressionEvaluator;
import com.easyshell.server.workflow.graph.ValidationIssue;
import com.easyshell.server.workflow.model.NodeType;
import com.easyshell.server.workflow.model.WorkflowDefinition;
import com.easyshell.server.workflow.model.WorkflowNode;
import com.easyshell.server.workflow.properties.WorkflowProperties;
import com.easyshell.server.workflow.service.WorkflowRunProvenanceService;
import com.easyshell.server.workflow.service.WorkflowRunProvenanceService.VerifiedIdentity;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * Approval executor, including {@code config.mode=human-confirm} (§3.8).
 *
 * <p>{@code PlanConfirmationManager} uses two ConcurrentHashMaps keyed by sessionId.
 * An SSE disconnect can leave its future unresolved and hold a worker; restart
 * clears the maps, and an initiator's session is unsuitable for alternate or remote
 * approvers. Workflow approvals release the thread and outlive connections,
 * processes, and machines. Use database state, in-process events, and a ten-second
 * fallback scan without changing the existing manager.</p>
 *
 * <p>Design §1.2 N4 placed human-confirm in M2, but it was included in M1 as an
 * approval configuration variant. It reuses the same row and suspend/resume
 * states. Only defaults differ: onTimeout is approve, requireComment is false,
 * and the title is prefixed with the localized equivalent of "Human confirmation".</p>
 */
@Slf4j
@Component
public class ApprovalNodeExecutor implements NodeExecutor {

    private static final Set<String> ON_TIMEOUT = Set.of("approve", "reject", "fail");
    private static final int MIN_TIMEOUT_SEC = 60;
    private static final int MAX_TIMEOUT_SEC = 604800;

    private final WorkflowApprovalStore approvalStore;
    private final WorkflowApprovalSuspensionService suspensionService;
    private final ExpressionEvaluator expressionEvaluator;
    private final WorkflowProperties properties;
    private final WorkflowRunProvenanceService provenanceService;

    public ApprovalNodeExecutor(WorkflowApprovalStore approvalStore, WorkflowApprovalSuspensionService suspensionService,
                                ExpressionEvaluator expressionEvaluator,
                                WorkflowProperties properties, WorkflowRunProvenanceService provenanceService) {
        this.approvalStore = approvalStore;
        this.suspensionService = suspensionService;
        this.expressionEvaluator = expressionEvaluator;
        this.properties = properties;
        this.provenanceService = provenanceService;
    }

    @Override
    public NodeType supports() {
        return NodeType.APPROVAL;
    }

    @Override
    public void validate(WorkflowNode node, WorkflowDefinition def, ValidationIssue.Sink issues) {
        if (node.configString("title") == null || node.configString("title").isBlank()) {
            issues.error("NODE_CONFIG_INVALID", "approval 节点缺少 title", node.getKey());
        }
        String onTimeout = node.configString("onTimeout", "reject");
        if (!ON_TIMEOUT.contains(onTimeout)) {
            issues.error("NODE_CONFIG_INVALID",
                    "onTimeout 必须是 approve / reject / fail，实际 " + onTimeout, node.getKey());
        }
        int timeoutSec = node.configInt("timeoutSec", properties.getApproval().getDefaultTimeoutSec());
        int effectiveMax = Math.min(MAX_TIMEOUT_SEC, properties.getApproval().getMaxWaitSeconds());
        if (timeoutSec < MIN_TIMEOUT_SEC || timeoutSec > effectiveMax) {
            issues.error("NODE_CONFIG_INVALID",
                    "timeoutSec 必须在 " + MIN_TIMEOUT_SEC + ".." + effectiveMax + " 之间，实际 " + timeoutSec,
                    node.getKey());
        }
    }

    @Override
    public NodeOutcome execute(NodeContext ctx) {
        WorkflowNode node = ctx.node();
        String runId = ctx.run().getId();
        VerifiedIdentity identity;
        try {
            identity = provenanceService.verifiedIdentity(runId);
        } catch (Exception ex) {
            identity = VerifiedIdentity.UNKNOWN;
        }
        if (identity != VerifiedIdentity.V3 && identity != VerifiedIdentity.LEGACY) {
            throw new NodeFailedException("APPROVAL_PROVENANCE_UNKNOWN", "审批运行来源无法验证");
        }

        // On resume, resolve the node from the existing approval decision without creating a second row.
        Long approvalId = ctx.nodeRun().getApprovalId();
        if (approvalId != null) {
            WorkflowApproval existing = approvalStore.findById(approvalId)
                    .filter(a -> java.util.Objects.equals(runId, a.getRunId())
                            && java.util.Objects.equals(node.getKey(), a.getNodeKey())
                            && java.util.Objects.equals(ctx.nodeRun().getNodeType(), a.getNodeType())
                            && NodeType.APPROVAL.code().equals(a.getNodeType()))
                    .orElseThrow(() -> new NodeFailedException("APPROVAL_MISMATCH", "审批绑定缺失或不匹配"));
            return completeByDecision(ctx, existing, identity);
        }

        boolean humanConfirm = "human-confirm".equals(node.configString("mode", "approval"));
        String title = node.configString("title");
        String renderedTitle = expressionEvaluator.renderTemplate(title,
                stringMap(node.getConfig() == null ? null : node.getConfig().get("parameters")),
                ctx.resolver(), ctx.variables()::addWarning);
        String detailTemplate = node.configString("detailTemplate");
        String detailJson = detailTemplate == null || detailTemplate.isBlank()
                ? defaultDetail(ctx)
                : expressionEvaluator.renderTemplate(detailTemplate,
                        stringMap(node.getConfig() == null ? null : node.getConfig().get("parameters")),
                        ctx.resolver(), ctx.variables()::addWarning);

        int timeoutSec = node.configInt("timeoutSec", properties.getApproval().getDefaultTimeoutSec());
        if (timeoutSec > properties.getApproval().getMaxWaitSeconds()) {
            ctx.variables().addWarning("APPROVAL_TIMEOUT_CAPPED: 旧版本确认等待已限制为部署配置上限");
        }
        timeoutSec = Math.min(timeoutSec, properties.getApproval().getMaxWaitSeconds());
        long approvalIdCreated = suspensionService.suspend(ctx,
                (humanConfirm ? "[人工确认] " : "") + renderedTitle, detailJson,
                "USER", timeoutSec);
        ctx.nodeRun().setApprovalId(approvalIdCreated);
        return NodeOutcome.WAITING;
    }

    /** On resume, map the decision to a terminal node state and output decision, comment, and decidedBy (§2.11). */
    private NodeOutcome completeByDecision(NodeContext ctx, WorkflowApproval approval, VerifiedIdentity identity) {
        WorkflowNode node = ctx.node();
        Map<String, Object> output = identity == VerifiedIdentity.V3
                ? NonHostApprovalResult.output(approval) : new LinkedHashMap<>();
        if (identity == VerifiedIdentity.LEGACY) {
            output.put("decision", approval.getStatus());
            output.put("comment", approval.getDecisionComment());
            output.put("decidedBy", approval.getDecidedBy());
        }
        switch (approval.getStatus()) {
            case "approved" -> {
                ctx.variables().putNodeOutput(node.getKey(), node.getOutputVar(), output);
                return NodeOutcome.SUCCEEDED;
            }
            case "rejected" -> throw new NodeFailedException("approval_rejected",
                    identity == VerifiedIdentity.V3 ? NonHostApprovalResult.rejectionMessage()
                            : "审批被拒绝: " + approval.getDecisionComment());
            case "timeout" -> {
                String onTimeout = node.configString("onTimeout", "reject");
                if ("approve".equals(onTimeout)) {
                    ctx.variables().putNodeOutput(node.getKey(), node.getOutputVar(), output);
                    return NodeOutcome.SUCCEEDED;
                }
                throw new NodeFailedException("approval_timeout",
                        "审批超时（onTimeout=" + onTimeout + "）");
            }
            case "cancelled" -> throw new NodeFailedException("approval_cancelled",
                    "审批已被取消（运行终止）");
            default -> throw new NodeFailedException("APPROVAL_PENDING",
                    "审批行状态异常: " + approval.getStatus());
        }
    }

    /** Default detail_json contents, rendered once at creation and kept immutable (§7.1.2). */
    private String defaultDetail(NodeContext ctx) {
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("runId", ctx.run().getId());
        detail.put("nodeKey", ctx.node().getKey());
        detail.put("nodeName", ctx.node().getName());
        detail.put("triggeredBy", ctx.run().getStartedBy());
        detail.put("triggeredAt", java.time.LocalDateTime.now().toString());
        try {
            return new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(detail);
        } catch (Exception e) {
            return "{}";
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, String> stringMap(Object value) {
        if (!(value instanceof Map<?, ?> map)) {
            return Map.of();
        }
        Map<String, String> result = new LinkedHashMap<>();
        map.forEach((key, item) -> result.put(String.valueOf(key), item == null ? null : String.valueOf(item)));
        return result;
    }
}
