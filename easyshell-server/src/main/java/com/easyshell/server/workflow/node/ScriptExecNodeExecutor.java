package com.easyshell.server.workflow.node;

import com.easyshell.server.ai.model.vo.RiskAssessment;
import com.easyshell.server.ai.risk.CommandRiskEngine;
import com.easyshell.server.ai.risk.RiskLevel;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.dto.TaskCreateRequest;
import com.easyshell.server.model.entity.Job;
import com.easyshell.server.model.entity.Task;
import com.easyshell.server.model.entity.WorkflowApproval;
import com.easyshell.server.model.entity.WorkflowNodeRun;
import com.easyshell.server.model.entity.WorkflowRun;
import com.easyshell.server.repository.AgentRepository;
import com.easyshell.server.repository.JobRepository;
import com.easyshell.server.repository.TaskRepository;
import com.easyshell.server.repository.TaskTargetSnapshotRepository;
import com.easyshell.server.repository.WorkflowApprovalRepository;
import com.easyshell.server.repository.WorkflowNodeRunRepository;
import com.easyshell.server.repository.WorkflowRunProvenanceRepository;
import com.easyshell.server.repository.WorkflowRunRepository;
import com.easyshell.server.service.ClusterService;
import com.easyshell.server.service.DispatchAuthority;
import com.easyshell.server.service.JobSendLedger;
import com.easyshell.server.service.TagService;
import com.easyshell.server.service.TaskService;
import com.easyshell.server.workflow.approval.WorkflowApprovalStore;
import com.easyshell.server.workflow.engine.NodeCancelledException;
import com.easyshell.server.workflow.engine.NodeContext;
import com.easyshell.server.workflow.engine.NodeExecutor;
import com.easyshell.server.workflow.engine.NodeFailedException;
import com.easyshell.server.workflow.engine.NodeOutcome;
import com.easyshell.server.workflow.engine.VariableStore;
import com.easyshell.server.workflow.expression.ExpressionEvaluator;
import com.easyshell.server.workflow.expression.ExpressionException;
import com.easyshell.server.workflow.expression.ShellSafeRenderer;
import com.easyshell.server.workflow.expression.SubstitutionGuard;
import com.easyshell.server.workflow.expression.WorkflowValuePolicy;
import com.easyshell.server.workflow.graph.DagValidator;
import com.easyshell.server.workflow.graph.ValidationIssue;
import com.easyshell.server.workflow.model.NodeType;
import com.easyshell.server.workflow.model.RenderResult;
import com.easyshell.server.workflow.model.WorkflowNode;
import com.easyshell.server.workflow.model.ValueType;
import com.easyshell.server.workflow.properties.WorkflowProperties;
import com.easyshell.server.websocket.AgentWebSocketHandler;
import com.easyshell.server.workflow.service.WorkflowRunProvenanceService;
import com.easyshell.server.service.HostIdentityService;
import com.easyshell.server.service.HostAclService;
import com.easyshell.server.workflow.gate.DispatchIntentHmac;
import com.easyshell.server.workflow.gate.WorkflowDispatchApprovalBindingService;
import com.easyshell.server.workflow.gate.WorkflowDispatchApprovalSuspensionService;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.beans.factory.annotation.Autowired;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Consumer;

/**
 * Execute script-exec nodes using the validation and rendering pipeline (§2.4.3),
 * polling protocol (§3.13), and dispatch authorization (§6.3.3).
 *
 * <p>Before creating the task, validate placeholder syntax, parameter keys, and raw
 * declarations. Resolve parameters to strings with {@code ExpressionEvaluator}, then
 * apply {@link WorkflowValuePolicy} (L1), {@link ShellSafeRenderer} (L2), and
 * {@link SubstitutionGuard} (L3). {@code createAndDispatch} applies the authoritative
 * {@link CommandRiskEngine} check (L4) before persisting and dispatching the rendered script.</p>
 *
 * <p>When exact approval is enabled, the approval binds the attempt's actual script,
 * target generations, and timeout. The dispatch gate must consume that binding before
 * persisting or dispatching the task. A workflow ancestor approval cannot substitute for it.</p>
 */
@Slf4j
@Component
public class ScriptExecNodeExecutor implements NodeExecutor {

    /** Hard limit for a single parameter value (§2.10, MAX_VALUE). */
    private static final int PARAM_VALUE_MAX_CHARS = 262144;
    private static final int AGENT_BATCH_SIZE = 500;

    private final TaskService taskService;
    private final ClusterService clusterService;
    private final TagService tagService;
    private final AgentRepository agentRepository;
    private final JobRepository jobRepository;
    private final TaskRepository taskRepository;
    private final WorkflowApprovalRepository approvalRepository;
    private final WorkflowNodeRunRepository nodeRunRepository;
    private final WorkflowRunRepository runRepository;
    private final EntityManager entityManager;
    private final ExpressionEvaluator expressionEvaluator;
    private final CommandRiskEngine riskEngine;
    private final DagValidator dagValidator;
    private final SensitiveDataFilter sensitiveDataFilter;
    private final ObjectMapper objectMapper;
    private final WorkflowProperties properties;

    /**
     * {@code createAndDispatch} schedules dispatch through an afterCommit callback.
     * Node executors run without a transaction on the engine pool, so open one here
     * to ensure transaction synchronization is active.
     */
    private final TransactionTemplate dispatchTransactionTemplate;
    private WorkflowRunProvenanceService provenanceService;
    private WorkflowRunProvenanceRepository provenanceRepository;
    private TaskTargetSnapshotRepository targetSnapshots;
    private HostIdentityService identities;
    private HostAclService hostAcl;
    private WorkflowDispatchApprovalSuspensionService dispatchSuspensions;
    private AgentWebSocketHandler agentSocket;

    @Autowired
    void setDispatchApprovalDependencies(HostIdentityService identities, HostAclService hostAcl,
                                        WorkflowDispatchApprovalSuspensionService dispatchSuspensions) {
        this.identities = identities;
        this.hostAcl = hostAcl;
        this.dispatchSuspensions = dispatchSuspensions;
    }

    @Autowired(required = false)
    void setAgentSocket(AgentWebSocketHandler agentSocket) {
        this.agentSocket = agentSocket;
    }

    @Autowired
    void setProvenanceDependencies(WorkflowRunProvenanceService provenanceService,
                                   WorkflowRunProvenanceRepository provenanceRepository,
                                   TaskTargetSnapshotRepository targetSnapshots) {
        this.provenanceService = Objects.requireNonNull(provenanceService);
        this.provenanceRepository = Objects.requireNonNull(provenanceRepository);
        this.targetSnapshots = Objects.requireNonNull(targetSnapshots);
    }

    public ScriptExecNodeExecutor(TaskService taskService,
                                  ClusterService clusterService,
                                  TagService tagService,
                                  AgentRepository agentRepository,
                                  JobRepository jobRepository,
                                  TaskRepository taskRepository,
                                  WorkflowApprovalRepository approvalRepository,
                                  WorkflowNodeRunRepository nodeRunRepository,
                                  WorkflowRunRepository runRepository,
                                  EntityManager entityManager,
                                  WorkflowApprovalStore approvalStore,
                                  ExpressionEvaluator expressionEvaluator,
                                  CommandRiskEngine riskEngine,
                                  DagValidator dagValidator,
                                  SensitiveDataFilter sensitiveDataFilter,
                                  ObjectMapper objectMapper,
                                  WorkflowProperties properties,
                                  PlatformTransactionManager transactionManager) {
        this.taskService = taskService;
        this.clusterService = clusterService;
        this.tagService = tagService;
        this.agentRepository = agentRepository;
        this.jobRepository = jobRepository;
        this.taskRepository = taskRepository;
        this.approvalRepository = approvalRepository;
        this.nodeRunRepository = Objects.requireNonNull(nodeRunRepository);
        this.runRepository = Objects.requireNonNull(runRepository);
        this.entityManager = Objects.requireNonNull(entityManager);
        this.expressionEvaluator = expressionEvaluator;
        this.riskEngine = riskEngine;
        this.dagValidator = dagValidator;
        this.sensitiveDataFilter = sensitiveDataFilter;
        this.objectMapper = objectMapper;
        this.properties = properties;
        this.dispatchTransactionTemplate = new TransactionTemplate(transactionManager);
    }

    @Override
    public NodeType supports() {
        return NodeType.SCRIPT_EXEC;
    }

    @Override
    public void validate(WorkflowNode node,
                         com.easyshell.server.workflow.model.WorkflowDefinition def,
                         ValidationIssue.Sink issues) {
        // Validate placeholder syntax and consistency with the raw parameter declarations (§2.3 and §2.4.4).
        String script = node.configString("script");
        Object rawTimeout = node.getConfig() == null ? null : node.getConfig().get("timeoutSeconds");
        if (rawTimeout != null && (!(rawTimeout instanceof Number number)
                || !Double.isFinite(number.doubleValue()) || number.doubleValue() != number.intValue()
                || number.intValue() <= 0)) {
            issues.error("SCRIPT_TIMEOUT_INVALID", "timeoutSeconds 必须是正整数", node.getKey());
        }
        if (node.configInt("timeoutSeconds", 3600) >= node.timeoutSecOrDefault(properties.getEngine().getDefaultNodeTimeoutSec())) {
            issues.warning("SCRIPT_TIMEOUT_EXCEEDS_NODE", "任务超时不小于节点等待超时；节点超时会请求停止远程脚本，最终结果以任务中心为准", node.getKey());
        }
        String scriptType = node.configString("scriptType", "shell");
        if (!"shell".equals(scriptType) && !"bash".equals(scriptType)) {
            issues.error("SCRIPT_TYPE_UNSUPPORTED", "工作流只支持 shell / bash 脚本", node.getKey());
            return;
        }
        if (script == null || script.isBlank()) {
            issues.error("NODE_CONFIG_INVALID", "script-exec 节点缺少 script", node.getKey());
            return;
        }
        for (String loose : ShellSafeRenderer.looseSlots(script)) {
            if (!ShellSafeRenderer.isWellFormedSlot(loose)) {
                issues.error("PARAM_SLOT_MALFORMED",
                        "占位符 " + loose + " 不合规：NAME 必须匹配 ^[A-Z][A-Z0-9_]*$", node.getKey());
            }
        }
        Set<String> slots = ShellSafeRenderer.slotNames(script);
        Set<String> rawSlots = ShellSafeRenderer.rawSlotNames(script);
        Map<String, String> parameters = stringMap(node.getConfig() == null ? null : node.getConfig().get("parameters"));
        List<String> rawParams = stringList(node.getConfig() == null ? null : node.getConfig().get("rawParams"));
        for (String slot : slots) {
            if (!parameters.containsKey(slot)) {
                issues.error("PARAM_MISSING",
                        "脚本占位符 {{" + slot + "}} 没有对应的 parameters 取值", node.getKey());
            }
        }
        for (String raw : rawSlots) {
            if (!rawParams.contains(raw)) {
                issues.error("PARAM_RAW_UNDECLARED",
                        "占位符 {{" + raw + ":raw}} 未在 rawParams 中声明", node.getKey());
            }
        }
        for (String raw : rawParams) {
            if (!rawSlots.contains(raw)) {
                issues.warning("PARAM_RAW_UNUSED",
                        "rawParams 声明了 " + raw + "，但脚本里没有 {{" + raw + ":raw}}", node.getKey());
            }
        }
        // Raw parameters require a riskPolicy that permits at least allow_medium (§2.4.4).
        if (!rawParams.isEmpty()) {
            String policy = node.configString("riskPolicy", "block");
            if (!"allow_medium".equals(policy) && !"strict".equals(policy)) {
                issues.error("RAW_REQUIRES_ALLOW_MEDIUM",
                        "声明了 raw 参数的节点必须把 riskPolicy 至少设为 allow_medium", node.getKey());
            }
        }
        // Targets are required.
        Map<String, Object> targets = node.configMap("targets");
        if (targets == null || targets.get("mode") == null) {
            issues.error("NODE_CONFIG_INVALID", "script-exec 节点缺少 targets.mode", node.getKey());
        } else if ("variable".equals(String.valueOf(targets.get("mode")))
                && (targets.get("variableRef") == null || String.valueOf(targets.get("variableRef")).isBlank())) {
            issues.error("NODE_CONFIG_INVALID",
                    "targets.mode=variable 时必须提供 variableRef", node.getKey());
        }
    }

    @Override
    public NodeOutcome execute(NodeContext ctx) {
        String taskId;
        synchronized (ctx.nodeCancelled()) {
            if (ctx.isCancelled()) throw new NodeCancelledException("节点已取消，停止派发");
            java.util.concurrent.atomic.AtomicBoolean rolledBack = new java.util.concurrent.atomic.AtomicBoolean();
            try {
                taskId = dispatchTransactionTemplate.execute(tx -> {
                    org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
                            new org.springframework.transaction.support.TransactionSynchronization() {
                                @Override public void afterCompletion(int status) {
                                    rolledBack.set(status == STATUS_ROLLED_BACK);
                                }
                            });
                    return prepareOrReuseTask(ctx);
                });
            } catch (RuntimeException failure) {
                // Dispatch is afterCommit only. A positively acknowledged rollback is evidence
                // that this invocation never published a new task; ambiguous commit stays unknown.
                if (ctx.nodeRun().getApprovalId() != null && rolledBack.get()) {
                    throw new NodeFailedException("DISPATCH_TRANSACTION_ROLLED_BACK",
                            "派发事务已回滚，未提交任务或发送作业", failure);
                }
                throw failure;
            }
        }
        if (taskId == null) {
            return NodeOutcome.WAITING;
        }
        ctx.nodeRun().setTaskId(taskId);
        try {
            pollTaskTerminal(ctx, taskId);
        } catch (RuntimeException | Error failure) {
            // The engine may time out a node before the polling loop reaches its own
            // deadline. In that case the node-cancel flag is already set and the poll
            // exits with NodeCancelledException; still request remote cancellation here
            // so an engine-level timeout does not leave the script running.
            if (ctx.isCancelled() || failure instanceof NodeCancelledException) {
                cancelRemoteJobs(taskId);
            }
            throw failure;
        }
        Object output = collectTaskOutput(taskId);
        ctx.variables().putNodeOutput(ctx.node().getKey(), ctx.node().getOutputVar(), output);
        return NodeOutcome.SUCCEEDED;
    }

    private String prepareOrReuseTask(NodeContext ctx) {
        LockedAttempt locked = findReusableTask(ctx);
        if (locked.reusableTaskId() != null) {
            return locked.reusableTaskId();
        }
        CreatedTask created = createTask(ctx, locked.run(), locked.attempt());
        if (created == null) {
            return null;
        }
        bindNode(ctx, locked.attempt(), created.task(), created.agentIds());
        return created.task().getId();
    }

    /** Lock the run and attempt. If a task is already bound, verify its evidence and reuse it without dispatching again. */
    private LockedAttempt findReusableTask(NodeContext ctx) {
        WorkflowNode node = ctx.node();
        String runId = ctx.run().getId();
        WorkflowRun run = runRepository.lockById(runId)
                .orElseThrow(() -> new NodeCancelledException("运行不存在，停止派发"));
        entityManager.refresh(run, LockModeType.PESSIMISTIC_WRITE);
        if (ctx.isCancelled() || !"running".equals(run.getStatus()) || !Boolean.FALSE.equals(run.getCancelRequested())) {
            throw new NodeCancelledException("运行已取消或不在运行中，停止派发");
        }
        WorkflowNodeRun attempt = nodeRunRepository.lockRunningAttempt(ctx.nodeRun().getId(), runId,
                node.getKey(), ctx.nodeRun().getAttempt())
                .orElseThrow(() -> new NodeFailedException("ATTEMPT_NOT_RUNNING", "节点 attempt 已不在运行中"));
        entityManager.refresh(attempt, LockModeType.PESSIMISTIC_WRITE);
        if (!"running".equals(attempt.getStatus()) || !runId.equals(attempt.getRunId())
                || !node.getKey().equals(attempt.getNodeKey())
                || !Objects.equals(ctx.nodeRun().getAttempt(), attempt.getAttempt())) {
            throw new NodeFailedException("ATTEMPT_NOT_RUNNING", "节点 attempt 已不在运行中");
        }
        String reusableTaskId = attempt.getTaskId() == null
                ? null : validateReuse(runId, ctx.run().getVersionId(), attempt.getTaskId());
        return new LockedAttempt(run, attempt, reusableTaskId);
    }

    /** Verify immutable provenance and the target snapshot before reuse. A mismatch fails the attempt without redispatching. */
    private String validateReuse(String runId, Long versionId, String taskId) {
        var provenance = provenanceRepository.findComplete(runId)
                .orElseThrow(() -> new IllegalStateException("Unknown run provenance"));
        if (!"HOST".equals(provenance.kind()) || versionId == null
                || provenance.versionId() != versionId
                || !provenance.taskIds().contains(taskId)
                || targetSnapshots.findComplete(taskId).isEmpty()) {
            throw new IllegalStateException("Invalid bound task provenance");
        }
        return taskId;
    }

    /** Validate the version, approval, and node configuration, then render, precheck risk, and create the single task. Return null while awaiting approval. */
    private CreatedTask createTask(NodeContext ctx, WorkflowRun run, WorkflowNodeRun attempt) {
        WorkflowNode node = ctx.node();
        String runId = run.getId();
        WorkflowApproval dispatchApproval = validateVersionAndApproval(ctx, run, attempt);
        DispatchConfig config = validateDispatchConfig(ctx, node);
        RenderedScript rendered = renderScript(ctx, config);
        enforceProvisionalRiskPolicy(ctx, config, rendered);
        Set<String> agentIds = resolveTargets(ctx, node);

        if (rendered.exactApprovals() && dispatchApproval == null
                && rendered.risk().getOverallRisk() != RiskLevel.LOW) {
            suspendForDispatchApproval(ctx, run, attempt, config, rendered, agentIds);
            return null;
        }

        // 8. Capture dispatch authority for the lambda. The default is no authority; an approved ancestor can provide it.
        Optional<WorkflowApproval> approvedAuthority = rendered.exactApprovals()
                ? Optional.ofNullable(dispatchApproval) : Optional.empty();
        DispatchAuthority authority =
                approvedAuthority.isPresent() ? DispatchAuthority.HUMAN_APPROVED : null;
        String evidenceRef = approvedAuthority.isPresent()
                ? "workflow_approval:" + runId + ":" + approvedAuthority.get().getId() : null;

        TaskCreateRequest request = new TaskCreateRequest();
        request.setName(execTokenName(ctx));
        // Dispatch the fully rendered script without parameters so ScriptParameterUtils cannot perform
        // a second unquoted substitution outside L1, L2, and L3 (§2.3).
        request.setScriptContent(rendered.rendered().rendered());
        request.setScriptType(config.scriptType());
        request.setAgentIds(new ArrayList<>(agentIds));
        request.setTimeoutSeconds(node.configInt("timeoutSeconds", 3600));

        ctx.nodeRun().setInputJson(inputJson(rendered.values(), config.rawParams()));
        ctx.nodeRun().setRawParams(String.join(",", config.rawParams()));

        if (ctx.isCancelled()) throw new NodeCancelledException("节点已取消，停止派发");
        Task task = taskService.createAndDispatch(request, ctx.run().getStartedBy(), authority, evidenceRef);
        return new CreatedTask(task, agentIds);
    }

    private WorkflowApproval validateVersionAndApproval(NodeContext ctx, WorkflowRun run,
                                                        WorkflowNodeRun attempt) {
        WorkflowNode node = ctx.node();
        String runId = run.getId();
        if (properties.getApproval().isDispatchEnabled()
                && !provenanceService.matchesExecutionDefinition(runId, ctx.definition())) {
            throw new NodeFailedException("WORKFLOW_VERSION_MISMATCH", "执行定义与不可变版本不一致");
        }
        WorkflowApproval dispatchApproval = null;
        if (properties.getApproval().isDispatchEnabled() && attempt.getApprovalId() != null) {
            dispatchApproval = approvalRepository.findById(attempt.getApprovalId())
                    .filter(a -> runId.equals(a.getRunId()) && node.getKey().equals(a.getNodeKey())
                            && "script-exec".equals(a.getNodeType()))
                    .orElseThrow(() -> new NodeFailedException("APPROVAL_MISMATCH", "派发审批绑定不匹配"));
            if (!"approved".equals(dispatchApproval.getStatus()) || dispatchApproval.getDecidedBy() == null
                    || !dispatchApproval.getDecidedBy().equals(run.getStartedBy())
                    || dispatchApproval.getExpiresAt() == null
                    || !dispatchApproval.getExpiresAt().isAfter(java.time.LocalDateTime.now())) {
                throw new NodeFailedException("DISPATCH_APPROVAL_REJECTED", "派发审批尚未批准、已拒绝或过期");
            }
        }
        return dispatchApproval;
    }

    private DispatchConfig validateDispatchConfig(NodeContext ctx, WorkflowNode node) {
        Map<String, Object> config = node.getConfig() == null ? Map.of() : node.getConfig();
        Object taskTimeout = config.get("timeoutSeconds");
        if (taskTimeout != null && (!(taskTimeout instanceof Number number)
                || !Double.isFinite(number.doubleValue()) || number.doubleValue() != number.intValue()
                || number.intValue() <= 0)) {
            throw new NodeFailedException("SCRIPT_TIMEOUT_INVALID", "timeoutSeconds 必须是正整数");
        }
        String script = node.configString("script");
        String scriptType = node.configString("scriptType", "shell");
        if (!"shell".equals(scriptType) && !"bash".equals(scriptType)) {
            throw new NodeFailedException("SCRIPT_TYPE_UNSUPPORTED", "工作流只支持 shell / bash 脚本");
        }
        if (script == null || script.isBlank()) {
            throw new NodeFailedException("NODE_CONFIG_INVALID", "script-exec 节点缺少 script");
        }
        Map<String, String> parameters = stringMap(config.get("parameters"));
        Set<String> rawParams = new LinkedHashSet<>(stringList(config.get("rawParams")));
        if (dagValidator.hasAiAncestor(ctx.definition(), node.getKey())) {
            if (!rawParams.isEmpty() || !ShellSafeRenderer.rawSlotNames(script).isEmpty()
                    || (config.get("rawParams") != null && !(config.get("rawParams") instanceof List<?>))) {
                throw new NodeFailedException("AI_OUTPUT_RAW_FORBIDDEN", "AI/LLM/classifier 祖先下禁止使用 rawParams");
            }
            Set<String> gates = dagValidator.dominatingApprovals(ctx.definition(), node.getKey());
            boolean approved = approvalRepository.findByRunId(ctx.run().getId()).stream().anyMatch(a ->
                    gates.contains(a.getNodeKey()) && "approval".equals(a.getNodeType())
                            && "approved".equals(a.getStatus()) && a.getDecidedBy() != null);
            if (!approved) {
                throw new NodeFailedException("AI_APPROVAL_REQUIRED", "AI 祖先脚本需要已由人工通过的支配审批");
            }
        }
        String onUnsafeValue = node.configString("onUnsafeValue", "reject");
        String riskPolicy = node.getRiskPolicy() != null ? node.getRiskPolicy() : node.configString("riskPolicy", "block");
        return new DispatchConfig(script, scriptType, parameters, rawParams, onUnsafeValue, riskPolicy);
    }

    private RenderedScript renderScript(NodeContext ctx, DispatchConfig config) {
        String script = config.script();
        Map<String, String> parameters = config.parameters();
        Set<String> rawParams = config.rawParams();

        // 1. Validate placeholder syntax, parameter keys, and raw declarations.
        // Reject malformed placeholder-like text, not valid tokens such as {{MSG}}.
        for (String loose : ShellSafeRenderer.looseSlots(script)) {
            if (!ShellSafeRenderer.isWellFormedSlot(loose)) {
                throw new NodeFailedException("PARAM_SLOT_MALFORMED",
                        "占位符 " + loose + " 不合规：NAME 必须匹配 ^[A-Z][A-Z0-9_]*$");
            }
        }
        for (String slot : ShellSafeRenderer.slotNames(script)) {
            if (!parameters.containsKey(slot)) {
                throw new NodeFailedException("PARAM_MISSING", "缺少参数 " + slot + " 的取值");
            }
        }
        for (String rawSlot : ShellSafeRenderer.rawSlotNames(script)) {
            if (!rawParams.contains(rawSlot)) {
                throw new NodeFailedException("PARAM_RAW_UNDECLARED",
                        "占位符 {{" + rawSlot + ":raw}} 未在 rawParams 中声明");
            }
        }

        // 2. Evaluate parameters on the server before starting the rendering pipeline (§2.3).
        Map<String, String> values = new java.util.LinkedHashMap<>();
        for (Map.Entry<String, String> entry : parameters.entrySet()) {
            String value;
            try {
                value = expressionEvaluator.resolveTemplateValue(entry.getValue(), ctx.resolver(),
                        ctx.variables()::addWarning);
            } catch (ExpressionException e) {
                throw new NodeFailedException(e.getCode(),
                        "参数 " + entry.getKey() + " 求值失败: " + e.getMessage());
            }
            values.put(entry.getKey(), value);
        }

        // 3. Apply the L1 value policy, including the three onUnsafeValue actions (§2.4.5).
        for (Map.Entry<String, String> entry : values.entrySet()) {
            String name = entry.getKey();
            String value = entry.getValue();
            boolean raw = rawParams.contains(name);
            if (WorkflowValuePolicy.check(name, value, raw) == WorkflowValuePolicy.ValueDisposition.REJECT) {
                String disposition = switch (config.onUnsafeValue() == null ? "reject" : config.onUnsafeValue()) {
                    case "raw" -> raw ? "accept" : "reject";
                    case "truncate" -> "truncate";
                    default -> "reject";
                };
                switch (disposition) {
                    case "accept" -> {
                        // L3 enforces character constraints for parameters declared raw.
                    }
                    case "truncate" -> {
                        int keep = safePrefixLength(value);
                        values.put(name, value.substring(0, keep));
                        ctx.variables().addWarning("参数 " + name + " 值越界，已截断到白名单边界（"
                                + keep + " 字符）");
                    }
                    default -> throw new NodeFailedException("PARAM_UNSAFE",
                            "参数 " + name + " 的值越出安全字符集（位置 "
                                    + WorkflowValuePolicy.firstOffendingChar(value) + "）");
                }
            }
        }

        // 4. Render quoted values (L2). Wrap values in single quotes and record ranges that cover only the replacements.
        RenderResult rendered = ShellSafeRenderer.render(script, values, rawParams);

        // 5. Apply the L3 substitution check to each segment.
        String reject = SubstitutionGuard.rejectSubstitution(rendered.rendered(), rendered.valueRanges());
        if (reject != null) {
            throw new NodeFailedException(reject, "参数值渲染结果被 L3 拒绝: " + reject);
        }

        // 6. Precheck L4 risk and its three riskPolicy modes. createAndDispatch makes the authoritative decision.
        RiskAssessment risk = riskEngine.assessScript(rendered.rendered());
        boolean exactApprovals = properties.getApproval().isDispatchEnabled();
        return new RenderedScript(rendered, values, risk, exactApprovals);
    }

    private void enforceProvisionalRiskPolicy(NodeContext ctx, DispatchConfig config, RenderedScript rendered) {
        RiskAssessment risk = rendered.risk();
        Optional<WorkflowApproval> riskAuthority = findApprovedAuthority(ctx);
        boolean exactApprovals = rendered.exactApprovals();
        if (exactApprovals && risk.getOverallRisk() == RiskLevel.BANNED) {
            throw new NodeFailedException("RISK_BLOCKED", "工作流禁止派发封禁命令");
        }
        if (!exactApprovals && riskAuthority.isEmpty()) {
            RiskLevel level = risk.getOverallRisk();
            if (level == RiskLevel.BANNED) {
                throw new NodeFailedException("RISK_BLOCKED",
                        "脚本命中封禁模式: " + String.join(",", risk.getBannedMatches())
                                + "（工作流派发审批绑定尚不可用）");
            }
            if (level == RiskLevel.HIGH) {
                throw new NodeFailedException("RISK_BLOCKED",
                        "高风险工作流派发审批绑定尚不可用，当前无法执行");
            }
            if (level == RiskLevel.MEDIUM && !"allow_medium".equals(config.riskPolicy())) {
                throw new NodeFailedException("RISK_BLOCKED",
                        "中风险脚本被 riskPolicy=" + config.riskPolicy() + " 拒绝；如需执行请改为 allow_medium"
                                + "；当前工作流派发审批绑定尚不可用");
            }
            if (level == RiskLevel.MEDIUM) {
                throw new NodeFailedException("WORKFLOW_DISPATCH_APPROVAL_UNAVAILABLE",
                        "工作流派发审批绑定尚不可用，无法为中风险脚本创建可执行的审批");
            }
        }
    }

    private void suspendForDispatchApproval(NodeContext ctx, WorkflowRun run, WorkflowNodeRun attempt,
                                            DispatchConfig config, RenderedScript rendered,
                                            Set<String> agentIds) {
        WorkflowNode node = ctx.node();
        String runId = run.getId();
        try {
            DispatchIntentHmac.fromEnvironment();
        } catch (IllegalArgumentException unavailable) {
            throw new BusinessException(503, "DISPATCH_CONFIRMATION_UNAVAILABLE: 派发确认密钥未配置或无效");
        }
        if (rendered.risk().getOverallRisk() == RiskLevel.MEDIUM && !"allow_medium".equals(config.riskPolicy())
                && !"strict".equals(config.riskPolicy())) {
            throw new NodeFailedException("RISK_BLOCKED", "节点风险策略不允许申请派发审批");
        }
        if (provenanceService.verifiedIdentity(runId) != WorkflowRunProvenanceService.VerifiedIdentity.LEGACY) {
            throw new NodeFailedException("APPROVAL_PROVENANCE_UNKNOWN", "运行版本来源无法验证");
        }
        List<DispatchIntentHmac.Target> targets = new ArrayList<>();
        for (String id : agentIds.stream().sorted().toList()) {
            var identity = identities.lock(id);
            if (!identity.active() || identity.generation() <= 0 || !agentRepository.existsById(id)) {
                throw new BusinessException(409, "HOST_IDENTITY_INVALID");
            }
            targets.add(new DispatchIntentHmac.Target(id, identity.generation()));
        }
        if (ctx.isCancelled()) throw new NodeCancelledException("节点已取消，停止审批");
        var intent = new WorkflowDispatchApprovalBindingService.Intent(runId, attempt.getId(), attempt.getAttempt(),
                run.getStartedBy(), rendered.rendered().rendered(), targets, node.configInt("timeoutSeconds", 3600), config.scriptType());
        String detail;
        try {
            Map<String, Object> payload = new java.util.LinkedHashMap<>();
            payload.put("scriptPreview", sensitiveDataFilter.filter(rendered.rendered().rendered()));
            payload.put("scriptType", config.scriptType());
            payload.put("targets", targets);
            payload.put("timeoutSeconds", intent.timeoutSec());
            payload.put("riskLevel", rendered.risk().getOverallRisk().name());
            String unsigned = objectMapper.writeValueAsString(payload);
            DispatchIntentHmac hmac = DispatchIntentHmac.fromEnvironment();
            payload.put("detailHmac", hmac.intentHmac(intent.runId(), intent.nodeRunId(), intent.attempt(),
                     intent.userId(), hmac.scriptHmac(unsigned), intent.targets(), intent.timeoutSec(), config.scriptType()));
            detail = objectMapper.writeValueAsString(payload);
        } catch (Exception failure) {
            throw new NodeFailedException("APPROVAL_DETAIL_INVALID", "无法生成审批快照");
        }
        long id = dispatchSuspensions.suspend(node.getKey(), intent, properties.getApproval().getDefaultTimeoutSec(), detail);
        ctx.nodeRun().setApprovalId(id);
    }

    /** Bind the task to the attempt and record provenance. Roll back the entire dispatch if this fails. */
    private void bindNode(NodeContext ctx, WorkflowNodeRun attempt, Task task, Set<String> agentIds) {
        if (taskRepository.markWorkflowSource(task.getId()) != 1 ||
                nodeRunRepository.bindTask(attempt.getId(), task.getId()) != 1) {
            throw new IllegalStateException("Unable to bind task to running attempt");
        }
        provenanceService.associateTask(ctx.run().getId(), task.getId());
        if (ctx.isCancelled()) throw new NodeCancelledException("节点已取消，回滚派发");
        ctx.nodeRun().setAgentVersions(agentVersionsJson(agentIds));
    }

    @Override
    public boolean retryable(Throwable t) {
        // A bound task is the durable operation. Never create a replacement task automatically,
        // even if transport/timeout exceptions are wrapped by another consumer.
        return false;
    }

    // ------------------------------------------------------------------
    // Internal helpers
    // ------------------------------------------------------------------

    private String inputJson(Map<String, String> values, Set<String> rawParams) {
        Map<String, Object> input = new java.util.LinkedHashMap<>();
        input.put("parameters", values);
        input.put("rawParams", new ArrayList<>(rawParams));
        try {
            return truncate(objectMapper.writeValueAsString(input), 65536);
        } catch (Exception e) {
            return "{}";
        }
    }

    /** execToken = runId:nodeKey:attempt, for idempotency and tracing back to the task and job (§3.5). */
    private String execTokenName(NodeContext ctx) {
        String token = ctx.run().getId() + ":" + ctx.node().getKey() + ":" + ctx.nodeRun().getAttempt();
        String name = ctx.node().getName() == null ? ctx.node().getKey() : ctx.node().getName();
        return truncate("[wf] " + name + " " + token, 120);
    }

    private static void forEachAgentBatch(Set<String> agentIds, Consumer<List<String>> action) {
        List<String> ids = new ArrayList<>(agentIds);
        for (int start = 0; start < ids.size(); start += AGENT_BATCH_SIZE) {
            action.accept(ids.subList(start, Math.min(start + AGENT_BATCH_SIZE, ids.size())));
        }
    }

    private void requireVariableAgents(List<String> batch) {
        var existing = new HashSet<>(entityManager.createQuery(
                        "select a.id from Agent a where a.id in :ids", String.class)
                .setParameter("ids", batch).getResultList());
        for (String agentId : batch) {
            if (!existing.contains(agentId)) {
                throw new NodeFailedException("WORKFLOW_TYPE_MISMATCH",
                        "targets.variableRef 引用的 agent 不存在: " + agentId);
            }
        }
    }

    /** Read version evidence at binding, independently of discovery and managed Agent instances. */
    private String agentVersionsJson(Set<String> agentIds) {
        Map<String, String> versions = new java.util.LinkedHashMap<>();
        forEachAgentBatch(agentIds, batch -> {
            Map<String, String> byId = new HashMap<>();
            var rows = entityManager.createQuery(
                            "select a.id, a.agentVersion from Agent a where a.id in :ids", Object[].class)
                    .setParameter("ids", batch).getResultList();
            for (Object[] row : rows) byId.put((String) row[0], String.valueOf(row[1]));
            for (String id : batch) {
                if (byId.containsKey(id)) versions.put(id, byId.get(id));
            }
        });
        try {
            return objectMapper.writeValueAsString(versions);
        } catch (Exception e) {
            return "{}";
        }
    }

    /**
     * Resolve targets in explicit, cluster, tag, or variable mode.
     * In variable mode, verify that every agentId in the resolved host list exists before execution (§2.7).
     */
    private Set<String> resolveTargets(NodeContext ctx, WorkflowNode node) {
        Map<String, Object> targets = node.configMap("targets");
        if (targets == null || targets.get("mode") == null) {
            throw new NodeFailedException("NODE_CONFIG_INVALID", "script-exec 节点缺少 targets.mode");
        }
        String mode = String.valueOf(targets.get("mode"));
        Set<String> agentIds = new LinkedHashSet<>();
        switch (mode) {
            case "explicit" -> {
                for (Object item : listOf(targets.get("agentIds"))) {
                    agentIds.add(String.valueOf(item));
                }
            }
            case "cluster" -> {
                List<Long> clusterIds = new ArrayList<>();
                for (Object item : listOf(targets.get("clusterIds"))) {
                    clusterIds.add(((Number) item).longValue());
                }
                agentIds.addAll(clusterService.getAgentIdsByClusterIds(clusterIds));
            }
            case "tag" -> {
                List<Long> tagIds = new ArrayList<>();
                for (Object item : listOf(targets.get("tagIds"))) {
                    tagIds.add(((Number) item).longValue());
                }
                agentIds.addAll(tagService.getAgentIdsByTagIds(tagIds));
            }
            case "variable" -> {
                String variableRef = String.valueOf(targets.get("variableRef"));
                Optional<Object> resolved = ctx.resolver().resolve(
                        com.easyshell.server.workflow.expression.ExpressionEvaluator.normalizePath(variableRef));
                if (resolved.isEmpty() || !(resolved.get() instanceof List<?> hosts) || hosts.isEmpty()) {
                    throw new NodeFailedException("WORKFLOW_TYPE_MISMATCH",
                            "targets.variableRef '" + variableRef + "' 解析结果不是非空字符串数组");
                }
                for (Object host : hosts) agentIds.add(String.valueOf(host));
                forEachAgentBatch(agentIds, this::requireVariableAgents);
            }
            default -> throw new NodeFailedException("NODE_CONFIG_INVALID", "未知 targets.mode: " + mode);
        }
        if (agentIds.isEmpty()) {
            throw new NodeFailedException("NODE_CONFIG_INVALID", "目标 agent 集合为空（mode=" + mode + "）");
        }
        return agentIds;
    }

    /** Poll every 1000 ms with ±20% jitter and check for cancellation on every poll (§3.13). */
    private void pollTaskTerminal(NodeContext ctx, String taskId) {
        long deadline = System.currentTimeMillis()
                + ctx.node().timeoutSecOrDefault(properties.getEngine().getDefaultNodeTimeoutSec()) * 1000L;
        int baseInterval = Math.max(100, properties.getEngine().getPollIntervalMs());
        while (true) {
            if (ctx.isCancelled()) {
                throw new NodeCancelledException("运行已取消，停止等待 task " + taskId);
            }
            // Only the terminal output step needs to load every Job and its output.
            if (jobRepository.existsByTaskIdAndStatus(taskId, JobSendLedger.UNKNOWN)) {
                jobRepository.findByTaskIdAndStatus(taskId, 0).forEach(taskService::expireQueuedJob);
                throw new NodeFailedException("TASK_OUTCOME_UNKNOWN",
                        "关联 task " + taskId + " 存在结果未知的 job；仅查证既有任务，禁止自动重派");
            }
            Optional<TaskRepository.TaskCountProjection> counts = taskRepository.findCountsById(taskId);
            if (counts.isPresent()) {
                TaskRepository.TaskCountProjection c = counts.get();
                int success = c.getSuccessCount() == null ? 0 : c.getSuccessCount();
                int failed = c.getFailedCount() == null ? 0 : c.getFailedCount();
                int total = c.getTotalCount() == null ? 0 : c.getTotalCount();
                boolean settled = total > 0 && success + failed >= total;
                if (settled) {
                    if (success == 0 && failed > 0) {
                        throw new NodeFailedException("TASK_FAILED",
                                "关联 task " + taskId + " 全部 job 失败（failed=" + failed + "/" + total + "）");
                    }
                    if (failed > 0) {
                        ctx.variables().addWarning("task " + taskId + " 部分 job 失败（failed="
                                + failed + "/" + total + "）");
                    }
                    return;
                }
            }
            if (System.currentTimeMillis() > deadline) {
                // The node's wait is bounded; the remote task is not automatically stopped by
                // TaskService. Ask the Agent to cancel each in-flight job, then let the normal
                // result/ledger path record the terminal evidence. Cancellation is best-effort.
                cancelRemoteJobs(taskId);
                throw new NodeFailedException("NODE_TIMEOUT",
                        "等待 task " + taskId + " 终态超时；已请求停止远程脚本，最终结果以任务中心为准");
            }
            long jittered = Math.round(baseInterval * (0.8 + 0.4 * ThreadLocalRandom.current().nextDouble()));
            try {
                Thread.sleep(jittered);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new NodeCancelledException("轮询被中断");
            }
        }
    }

    private void cancelRemoteJobs(String taskId) {
        if (agentSocket == null) return;
        try {
            for (Job job : jobRepository.findByTaskId(taskId)) {
                Integer status = job.getStatus();
                if (Integer.valueOf(0).equals(status) && taskService.expireQueuedJob(job)) continue;
                if (status != null && (status == 0 || status == 1)) {
                    agentSocket.cancelJob(job.getAgentId(), job.getId());
                }
            }
        } catch (RuntimeException unavailable) {
            log.warn("Cannot request job cancellation for workflow task {}", taskId);
        }
    }

    /** Collect job output for the node, using parsed JSON when possible and strings otherwise. */
    private Object collectTaskOutput(String taskId) {
        List<Job> jobs = jobRepository.findByTaskId(taskId);
        StringBuilder text = new StringBuilder();
        for (Job job : jobs) {
            if (job.getOutput() == null || job.getOutput().isBlank()) {
                continue;
            }
            if (text.length() > 0) {
                text.append('\n');
            }
            text.append(job.getOutput());
        }
        String raw = sensitiveDataFilter.filter(text.toString());
        Object parsed = ExpressionEvaluator.parseJson(raw);
        return parsed != null ? parsed : raw;
    }

    /** Approval authority comes from a topological approval ancestor or this node's dynamic MEDIUM-risk approval (§6.3.3). */
    private Optional<WorkflowApproval> findApprovedAuthority(NodeContext ctx) {
        Set<String> ancestors = dagValidator.ancestorMap(ctx.definition())
                .getOrDefault(ctx.node().getKey(), Set.of());
        for (WorkflowApproval approval : approvalRepository.findByRunId(ctx.run().getId())) {
            if (!"approved".equals(approval.getStatus()) || approval.getDecidedBy() == null) {
                continue;
            }
            if (approval.getNodeKey().equals(ctx.node().getKey()) || ancestors.contains(approval.getNodeKey())) {
                return Optional.of(approval);
            }
        }
        return Optional.empty();
    }

    /** For debugging only, onUnsafeValue=truncate stops at the allowed-character boundary (§2.4.5). */
    private static int safePrefixLength(String value) {
        int keep = 0;
        while (keep < value.length()) {
            String prefix = value.substring(0, keep + 1);
            if (WorkflowValuePolicy.check("x", prefix, false)
                    == WorkflowValuePolicy.ValueDisposition.REJECT) {
                break;
            }
            keep++;
        }
        return keep;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, String> stringMap(Object value) {
        if (!(value instanceof Map<?, ?> map)) {
            return new java.util.LinkedHashMap<>();
        }
        Map<String, String> result = new java.util.LinkedHashMap<>();
        map.forEach((key, item) -> result.put(String.valueOf(key), item == null ? null : String.valueOf(item)));
        return result;
    }

    @SuppressWarnings("unchecked")
    private static List<String> stringList(Object value) {
        if (!(value instanceof List<?> list)) {
            return List.of();
        }
        List<String> result = new ArrayList<>();
        for (Object item : list) {
            result.add(String.valueOf(item));
        }
        return result;
    }

    private static List<Object> listOf(Object value) {
        return value instanceof List<?> list ? new ArrayList<>((List<Object>) list) : List.of();
    }

    private static String truncate(String value, int max) {
        if (value == null) {
            return null;
        }
        return value.length() <= max ? value : value.substring(0, max) + "...";
    }

    private record LockedAttempt(WorkflowRun run, WorkflowNodeRun attempt, String reusableTaskId) {
    }

    private record DispatchConfig(String script, String scriptType, Map<String, String> parameters,
                                  Set<String> rawParams, String onUnsafeValue, String riskPolicy) {
    }

    private record RenderedScript(RenderResult rendered, Map<String, String> values,
                                  RiskAssessment risk, boolean exactApprovals) {
    }

    private record CreatedTask(Task task, Set<String> agentIds) {
    }
}
