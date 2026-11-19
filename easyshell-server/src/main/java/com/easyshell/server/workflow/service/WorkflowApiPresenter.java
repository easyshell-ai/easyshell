package com.easyshell.server.workflow.service;

import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.model.entity.Workflow;
import com.easyshell.server.model.entity.WorkflowApproval;
import com.easyshell.server.model.entity.WorkflowNodeRun;
import com.easyshell.server.model.entity.WorkflowRun;
import com.easyshell.server.model.vo.WorkflowApprovalVO;
import com.easyshell.server.model.vo.WorkflowNodeRunVO;
import com.easyshell.server.model.vo.WorkflowRunDetailVO;
import com.easyshell.server.model.vo.WorkflowRunVO;
import com.easyshell.server.model.vo.WorkflowSummaryVO;
import com.easyshell.server.repository.WorkflowRepository;
import com.easyshell.server.repository.WorkflowRunRepository;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.data.domain.Page;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.time.LocalDateTime;

/**
 * 工作流 REST 的<b>出站装配</b>：实体 → VO。
 *
 * <p>为什么集中在这一类：run / nodeRun / approval 三张表的落库列是文本形态
 * （{@code input_json}、{@code variables_json}、{@code current_nodes}、{@code detail_json}），
 * 而 API 契约要的是对象与数组。解析逻辑写一遍就够了——写在 Controller 里会出现四份
 * 拷贝，写在前端就意味着把存储形态泄漏给浏览器。这里同时是 §6.7.3 出口 1/2 的落点：
 * {@code workflow_run.input_json} / {@code variables_json} <b>出站前</b>过
 * {@link SensitiveDataFilter}（掩码统一为 {@code ***}，禁止第二套掩码实现）。</p>
 *
 * <p>无状态、无事务：只做形态翻译与脱敏，不写库。</p>
 */
@Slf4j
@Component
public class WorkflowApiPresenter {

    private final ObjectMapper objectMapper;
    private final SensitiveDataFilter sensitiveDataFilter;
    private final WorkflowRepository workflowRepository;
    private final WorkflowRunRepository runRepository;

    public WorkflowApiPresenter(ObjectMapper objectMapper, SensitiveDataFilter sensitiveDataFilter,
                                WorkflowRepository workflowRepository,
                                WorkflowRunRepository runRepository) {
        this.objectMapper = objectMapper;
        this.sensitiveDataFilter = sensitiveDataFilter;
        this.workflowRepository = workflowRepository;
        this.runRepository = runRepository;
    }

    // ------------------------------------------------------------------
    // run / nodeRun
    // ------------------------------------------------------------------

    /** 控制摘要是独立白名单，不能沿用包含动态快照的详情 VO。 */
    public record RunControlSummary(String id, Long workflowId, Long versionId, Integer versionNo,
                                    String triggerType, String status, Boolean cancelRequested,
                                    Long startedBy, LocalDateTime createdAt, LocalDateTime startedAt,
                                    LocalDateTime finishedAt, Long durationMs) {}

    public RunControlSummary runControlSummary(WorkflowRun run) {
        if (run == null) return null;
        return new RunControlSummary(run.getId(), run.getWorkflowId(), run.getVersionId(), run.getVersionNo(),
                run.getTriggerType(), run.getStatus(), Boolean.TRUE.equals(run.getCancelRequested()),
                run.getStartedBy(), run.getCreatedAt(), run.getStartedAt(), run.getFinishedAt(), run.getDurationMs());
    }

    public WorkflowRunVO run(WorkflowRun run) {
        if (run == null) {
            return null;
        }
        return WorkflowRunVO.builder()
                .id(run.getId())
                .workflowId(run.getWorkflowId())
                .versionId(run.getVersionId())
                .versionNo(run.getVersionNo())
                .triggerType(run.getTriggerType())
                .status(run.getStatus())
                .input(readMap(mask(run.getInputJson())))
                .output(readMap(mask(run.getOutputJson())))
                .errorMessage(mask(run.getErrorMessage()))
                .variables(readMap(mask(run.getVariablesJson())))
                .variablesTruncated(Boolean.TRUE.equals(run.getVariablesTruncated()))
                .currentNodes(readKeys(run.getCurrentNodes()))
                .cancelRequested(Boolean.TRUE.equals(run.getCancelRequested()))
                .startedBy(run.getStartedBy())
                .createdAt(run.getCreatedAt())
                .startedAt(run.getStartedAt())
                .finishedAt(run.getFinishedAt())
                .durationMs(run.getDurationMs())
                .build();
    }

    public WorkflowNodeRunVO nodeRun(WorkflowNodeRun nodeRun) {
        if (nodeRun == null) {
            return null;
        }
        return WorkflowNodeRunVO.builder()
                .id(nodeRun.getId())
                .runId(nodeRun.getRunId())
                .nodeKey(nodeRun.getNodeKey())
                .nodeType(nodeRun.getNodeType())
                .attempt(nodeRun.getAttempt())
                .status(nodeRun.getStatus())
                .taskId(nodeRun.getTaskId())
                // MF-13：input_json 存的是渲染后的 parameters Map，值可能就是凭据（PAT 等）。
                // 落库保留原文供审计，但出站前必须与 run 级快照同样脱敏（§6.7.3 出口 1/2，
                // 复用同一个 SensitiveDataFilter，不写第二套掩码）。
                .input(readMap(mask(nodeRun.getInputJson())))
                .output(nodeOutput(nodeRun))
                .errorMessage(mask(nodeRun.getErrorMessage()))
                .warningMessage(mask(nodeRun.getWarningMessage()))
                .createdAt(nodeRun.getCreatedAt())
                .startedAt(nodeRun.getStartedAt())
                .finishedAt(nodeRun.getFinishedAt())
                .durationMs(nodeRun.getDurationMs())
                .build();
    }

    public List<WorkflowNodeRunVO> nodeRuns(List<WorkflowNodeRun> nodeRuns) {
        if (nodeRuns == null || nodeRuns.isEmpty()) {
            return List.of();
        }
        return nodeRuns.stream().map(this::nodeRun).toList();
    }

    public WorkflowRunDetailVO runDetail(WorkflowRun run, List<WorkflowNodeRun> nodeRuns) {
        return new WorkflowRunDetailVO(run(run), nodeRuns(nodeRuns));
    }

    // ------------------------------------------------------------------
    // approval
    // ------------------------------------------------------------------

    /** 独立白名单：不能复用含动态内容的完整审批 VO。 */
    public record RestrictedApprovalSummary(Long id, String status, LocalDateTime expiresAt,
                                            boolean canReject, boolean canApprove) {}

    public RestrictedApprovalSummary restrictedApproval(WorkflowApproval approval) {
        return new RestrictedApprovalSummary(approval.getId(), approval.getStatus(), approval.getExpiresAt(),
                false, false);
    }

    public WorkflowApprovalVO approval(WorkflowApproval approval,
            com.easyshell.server.workflow.controller.WorkflowAccess.ApprovalCapabilities capabilities) {
        return approval(approval, capabilities, null, null);
    }

    public WorkflowApprovalVO approval(WorkflowApproval approval,
            com.easyshell.server.workflow.controller.WorkflowAccess.ApprovalCapabilities capabilities,
            java.util.Map<String, WorkflowRun> runsById, java.util.Map<Long, Workflow> workflowsById) {
        WorkflowApprovalVO result = approval(approval, runsById, workflowsById);
        if (result == null) return null;
        var effective = capabilities == null
                ? com.easyshell.server.workflow.controller.WorkflowAccess.ApprovalCapabilities.unavailable("APPROVAL_DATA_UNAVAILABLE")
                : capabilities;
        result.setCanApprove(effective.canApprove());
        result.setCanReject(effective.canReject());
        result.setApproveUnavailableReason(effective.approveUnavailableReason());
        result.setRejectUnavailableReason(effective.rejectUnavailableReason());
        return result;
    }

    public WorkflowApprovalVO approval(WorkflowApproval approval) {
        return approval(approval, null, null);
    }

    private WorkflowApprovalVO approval(WorkflowApproval approval,
            java.util.Map<String, WorkflowRun> runsById, java.util.Map<Long, Workflow> workflowsById) {
        if (approval == null) {
            return null;
        }
        Long workflowId = null;
        String workflowName = null;
        // run → workflow 反查：审批中心列表要显示"哪个工作流"，实体上没有这个维度
        WorkflowRun run = runsById == null
                ? runRepository.findById(approval.getRunId()).orElse(null)
                : runsById.get(approval.getRunId());
        workflowId = run == null ? null : run.getWorkflowId();
        if (workflowId != null) {
            Workflow workflow = workflowsById == null
                    ? workflowRepository.findById(workflowId).orElse(null)
                    : workflowsById.get(workflowId);
            workflowName = workflow == null ? null : workflow.getName();
        }
        return WorkflowApprovalVO.builder()
                .id(approval.getId())
                .runId(approval.getRunId())
                .workflowId(workflowId)
                .workflowName(workflowName)
                .nodeKey(approval.getNodeKey())
                .nodeType(approval.getNodeType())
                .title(mask(approval.getTitle()))
                .detail(approvalDetail(approval))
                .riskLevel(approval.getRiskLevel())
                .riskMatches(approval.getRiskMatches())
                .status(approval.getStatus())
                .approverRole(approval.getApproverRole())
                .decidedBy(approval.getDecidedBy())
                .decidedAt(approval.getDecidedAt())
                .reason(mask(approval.getDecisionComment()))
                .expiresAt(approval.getExpiresAt())
                .createdAt(approval.getCreatedAt())
                .build();
    }

    public List<WorkflowApprovalVO> approvals(List<WorkflowApproval> approvals) {
        if (approvals == null || approvals.isEmpty()) {
            return List.of();
        }
        return approvals.stream().map(this::approval).toList();
    }

    // ------------------------------------------------------------------
    // 内部：存储形态 → API 形态
    // ------------------------------------------------------------------

    /** §6.7.3 出口 1/2：run 级快照出站前脱敏（掩码统一 ***） */
    private String mask(String json) {
        return json == null ? null : sensitiveDataFilter.filter(json);
    }

    /** Explicit legacy preview/corruption markers without exposing stored fingerprints. */
    private Map<String, Object> nodeOutput(WorkflowNodeRun row) {
        String json = row.getOutputJson();
        if (json == null) return null;
        if (row.getPreviewSha256() != null) {
            return Map.of("_outputState", "preview", "preview", mask(json));
        }
        try {
            Object value = objectMapper.readerFor(Object.class)
                    .with(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readValue(json);
            if (value instanceof Map<?, ?>) return readMap(mask(json));
            Map<String, Object> wrapped = new LinkedHashMap<>();
            wrapped.put("_outputState", "complete");
            wrapped.put("result", sensitiveDataFilter.filterJson(value));
            return wrapped;
        } catch (Exception invalid) {
            return Map.of("_outputState", "damaged", "message", "保存的节点输出损坏");
        }
    }

    private Map<String, Object> readMap(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            return objectMapper.readValue(json, new TypeReference<LinkedHashMap<String, Object>>() {});
        } catch (Exception e) {
            // 快照列写坏不应让整个详情 500：按"不存在"处理（G-10 同精神）。
            // 不记录异常 message：Jackson 可能回显 payload 片段（含凭据）
            log.warn("Workflow snapshot column is not a JSON object（内容已隐去）");
            return null;
        }
    }

    /** current_nodes 快照列是 JSON 数组文本（"[]" / "[\"n1\",\"n2\"]"） */
    private List<String> readKeys(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            return objectMapper.readValue(json, new TypeReference<ArrayList<String>>() {});
        } catch (Exception e) {
            log.warn("Workflow current_nodes column is not a JSON array（内容已隐去）");
            return List.of();
        }
    }
    /** Strict parsing precedes masking; never reinterpret damaged signed script details as text. */
    private Map<String, Object> approvalDetail(WorkflowApproval approval) {
        String raw = approval.getDetailJson();
        if (raw == null || raw.isBlank()) return null;
        try {
            Object value = objectMapper.copy()
                    .enable(com.fasterxml.jackson.core.JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                    .readerFor(Object.class)
                    .with(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .readValue(raw);
            if (!(value instanceof Map<?, ?>)) return null;
            @SuppressWarnings("unchecked")
            Map<String, Object> safe = (Map<String, Object>) sensitiveDataFilter.filterJson(value);
            return safe;
        } catch (Exception invalid) {
            String text = raw.stripLeading();
            if (!"approval".equals(approval.getNodeType()) || text.startsWith("{") || text.startsWith("[")
                    || text.startsWith("\"") || text.startsWith("true") || text.startsWith("false")
                    || text.startsWith("null") || (!text.isEmpty() && (text.charAt(0) == '-' || Character.isDigit(text.charAt(0))))) return null;
            return Map.of("format", "text", "text", sensitiveDataFilter.filter(raw));
        }
    }

    /** Read-only DTOs keep historical aggregates out of managed workflow entities. */
    public Page<WorkflowSummaryVO> workflowPage(Page<Workflow> page) {
        Map<Long, WorkflowRunRepository.WorkflowRunStatistics> statistics = new LinkedHashMap<>();
        if (!page.isEmpty()) {
            for (var row : runRepository.aggregateByWorkflowIds(page.getContent().stream().map(Workflow::getId).toList())) {
                statistics.put(row.getWorkflowId(), row);
            }
        }
        return page.map(workflow -> {
            var row = statistics.get(workflow.getId());
            return row == null ? WorkflowSummaryVO.from(workflow, 0, 0, 0, 0, 0, 0, 0, null)
                    : WorkflowSummaryVO.from(workflow, row.getRunCount(), row.getSuccessCount(),
                    row.getFailedCount(), row.getCancelledCount(), row.getTimeoutCount(), row.getRunningCount(),
                    row.getUnknownCount(), row.getLastRunAt());
        });
    }
}
