package com.easyshell.server.workflow.service;

import com.easyshell.server.ai.model.vo.RiskAssessment;
import com.easyshell.server.ai.risk.CommandRiskEngine;
import com.easyshell.server.ai.risk.RiskLevel;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.common.exception.WorkflowRiskBlockedException;
import com.easyshell.server.model.entity.Workflow;
import com.easyshell.server.model.entity.WorkflowRun;
import com.easyshell.server.model.vo.WorkflowRiskBlockedVO;
import com.easyshell.server.model.vo.WorkflowTestRunVO;
import com.easyshell.server.repository.WorkflowRunRepository;
import com.easyshell.server.repository.WorkflowVersionRepository;
import com.easyshell.server.service.AuditLogService;
import com.easyshell.server.service.ClusterService;
import com.easyshell.server.service.TagService;
import com.easyshell.server.workflow.expression.ExpressionEvaluator;
import com.easyshell.server.workflow.expression.ExpressionException;
import com.easyshell.server.workflow.expression.ShellSafeRenderer;
import com.easyshell.server.workflow.expression.SubstitutionGuard;
import com.easyshell.server.workflow.expression.VariableResolver;
import com.easyshell.server.workflow.expression.WorkflowValuePolicy;
import com.easyshell.server.workflow.model.NodeType;
import com.easyshell.server.workflow.model.RenderResult;
import com.easyshell.server.workflow.model.ValueType;
import com.easyshell.server.workflow.model.WorkflowDefinition;
import com.easyshell.server.workflow.model.WorkflowNode;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Single-node test runs (POST /runs/{runId}/nodes/{nodeKey}/test-run, §6.1, M1 option 3).
 *
 * <p>M1 only previews: it renders the input and assesses risk through the
 * six-step pipeline (§2.4.3), including static checks, expression evaluation,
 * and L1 through L4. It does not create Task or Job rows or send work to agents.
 * Actual execution and output collection need run context and attempt tracking
 * and are deferred to M2 (E2).</p>
 *
 * <p>Keep every validation layer. A 449 response contains only the risk level
 * and matched patterns.</p>
 */
@Slf4j
@Service
public class WorkflowTestRunService {

    private static final java.util.regex.Pattern EXACT_TEMPLATE =
            java.util.regex.Pattern.compile("^\\$\\{([^{}]+)}$");

    private final WorkflowRunRepository runRepository;
    private final WorkflowVersionRepository versionRepository;
    private final ExpressionEvaluator expressionEvaluator;
    private final CommandRiskEngine riskEngine;
    private final SensitiveDataFilter sensitiveDataFilter;
    private final AuditLogService auditLogService;
    private final ObjectMapper objectMapper;
    private final ClusterService clusterService;
    private final TagService tagService;

    public WorkflowTestRunService(WorkflowRunRepository runRepository,
                                  WorkflowVersionRepository versionRepository,
                                  ExpressionEvaluator expressionEvaluator,
                                  CommandRiskEngine riskEngine,
                                  SensitiveDataFilter sensitiveDataFilter,
                                  AuditLogService auditLogService,
                                  ObjectMapper objectMapper,
                                  ClusterService clusterService,
                                  TagService tagService) {
        this.runRepository = runRepository;
        this.versionRepository = versionRepository;
        this.expressionEvaluator = expressionEvaluator;
        this.riskEngine = riskEngine;
        this.sensitiveDataFilter = sensitiveDataFilter;
        this.auditLogService = auditLogService;
        this.objectMapper = objectMapper;
        this.clusterService = clusterService;
        this.tagService = tagService;
    }

    /**
     * Preview a node after the run passes access checks.
     *
     * @throws BusinessException for invalid parameters, expressions, or interpolation (400), or failed risk checks (449)
     */
    public WorkflowTestRunVO testRun(WorkflowRun run, Workflow workflow, String nodeKey,
                                     Long userId, String username) {
        if (!java.util.Objects.equals(run.getWorkflowId(), workflow.getId())) {
            throw new BusinessException(404, "WORKFLOW_NOT_FOUND: 运行与工作流不匹配");
        }
        WorkflowDefinition def = loadDefinition(run.getVersionId(), workflow.getId());
        WorkflowNode node = def.nodeByKey(nodeKey);
        if (node == null) {
            throw new BusinessException(404, "WORKFLOW_NOT_FOUND: 运行定义中不存在节点 " + nodeKey);
        }
        Map<String, Object> input = parseInput(run.getInputJson());
        VariableResolver resolver = new RunInputResolver(run, workflow, input);
        List<String> warnings = new ArrayList<>();

        if (node.nodeType() == null) throw new BusinessException(400, "NODE_CONFIG_INVALID: 未知节点类型");
        validatePreviewConfig(node);
        WorkflowTestRunVO result;
        try {
        validatePreviewTemplates(node, resolver, warnings);
        result = switch (node.nodeType()) {
            case SCRIPT_EXEC -> previewScriptExec(node, resolver, warnings);
            case CONDITION -> previewCondition(node, resolver);
            case START -> previewStart(node, def, resolver, warnings);
            case TRANSFORM -> previewMappings(node, "mappings", resolver, warnings);
            case END -> previewMappings(node, "outputs", resolver, warnings);
            case AI_ANALYZE -> WorkflowTestRunVO.builder()
                    .nodeKey(nodeKey)
                    .nodeType(NodeType.AI_ANALYZE.code())
                    .status("incomplete")
                    .riskMatches(List.of())
                    .warnings(List.of("AI 节点试运行不会调用模型，请在真实运行中验证"))
                    .build();
            case LLM, CLASSIFIER -> WorkflowTestRunVO.builder()
                    .nodeKey(nodeKey)
                    .nodeType(node.nodeType().code())
                    .status("incomplete")
                    .riskMatches(List.of())
                    .warnings(List.of("试运行不会调用模型/执行代码"))
                    .build();
            case CODE -> WorkflowTestRunVO.builder()
                    .nodeKey(nodeKey)
                    .nodeType(NodeType.CODE.code())
                    .status("unavailable")
                    .riskMatches(List.of())
                    .warnings(List.of("该入口仅预演，不执行代码；请使用节点编辑器的隔离代码样例运行"))
                    .build();
            case NOTIFY -> previewNotify(node);
            case APPROVAL, WAIT -> WorkflowTestRunVO.builder()
                    .nodeKey(nodeKey)
                    .nodeType(node.nodeType().code())
                    .status("incomplete")
                    .riskMatches(List.of())
                    .warnings(List.of("预演不等待、不创建确认或恢复下游，请运行工作流验证"))
                    .build();
        };
        } catch (ExpressionException missing) {
            if (!ExpressionException.REFERENCE_NOT_FOUND.equals(missing.getCode())) {
                throw new BusinessException(400, missing.getCode() + ": 预演表达式无效");
            }
            warnings.add("PREVIEW_INPUT_UNAVAILABLE: 预演仅提供运行输入，不加载上游节点输出");
            result = WorkflowTestRunVO.builder().nodeKey(nodeKey).nodeType(node.getType())
                    .status("incomplete").riskMatches(List.of()).warnings(filterWarnings(warnings)).build();
        }

        auditLogService.log(userId, username, "WORKFLOW_TEST_RUN", "workflow_run", run.getId(),
                "node=" + nodeKey + ", status=" + result.getStatus()
                        + ", risk=" + result.getRiskLevel(), null, "success");
        return result;
    }

    private void validatePreviewConfig(WorkflowNode node) {
        switch (node.nodeType()) {
            case SCRIPT_EXEC -> {
                if (node.configString("script") == null || node.configString("script").isBlank())
                    throw new BusinessException(400, "NODE_CONFIG_INVALID: 缺少脚本");
                Set<String> names = stringMap(node.getConfig().get("parameters")).keySet();
                for (String slot : ShellSafeRenderer.slotNames(node.configString("script")))
                    if (!names.contains(slot)) throw new BusinessException(400, "PARAM_MISSING: 缺少脚本参数");
                for (String slot : ShellSafeRenderer.looseSlots(node.configString("script")))
                    if (!ShellSafeRenderer.isWellFormedSlot(slot)) throw new BusinessException(400, "PARAM_SLOT_MALFORMED");
                List<String> raw = stringList(node.getConfig().get("rawParams"));
                for (String slot : ShellSafeRenderer.rawSlotNames(node.configString("script")))
                    if (!raw.contains(slot)) throw new BusinessException(400, "PARAM_RAW_UNDECLARED");
                Object timeout = node.getConfig().get("timeoutSeconds");
                if (timeout != null && (!(timeout instanceof Number number) || !Double.isFinite(number.doubleValue())
                        || number.doubleValue() != number.intValue() || number.intValue() <= 0))
                    throw new BusinessException(400, "SCRIPT_TIMEOUT_INVALID");
            }
            case TRANSFORM, END -> {
                List<Object> rows = node.configList(node.nodeType() == NodeType.END ? "outputs" : "mappings");
                if (rows == null && node.nodeType() == NodeType.END) return;
                if (rows == null || rows.size() > 50 || (rows.isEmpty() && node.nodeType() == NodeType.TRANSFORM))
                    throw new BusinessException(400, "NODE_CONFIG_INVALID: 映射行数无效");
                Set<String> names = new java.util.HashSet<>();
                for (Object item : rows) {
                    if (!(item instanceof Map<?, ?> row) || !(row.get("name") instanceof String name)
                            || name.isBlank() || !names.add(name) || !(row.get("value") instanceof String value)
                            || (node.nodeType() == NodeType.TRANSFORM && (value.isBlank()
                                || !com.easyshell.server.workflow.graph.DagValidator.NODE_KEY.matcher(name).matches())))
                        throw new BusinessException(400, "NODE_CONFIG_INVALID: 映射行无效");
                }
            }
            case WAIT -> {
                int duration = node.configInt("durationSec", 0);
                if (duration < 1 || duration > 3600) throw new BusinessException(400, "NODE_CONFIG_INVALID: 等待时长无效");
            }
            case CONDITION -> {
                String expression = node.configString("expression");
                if (expression == null || expression.isBlank() || !expressionEvaluator.staticAnalyze(expression).isEmpty())
                    throw new BusinessException(400, "EXPRESSION_SYNTAX: 条件表达式无效");
            }
            case NOTIFY -> {
                if (node.configList("channels") == null || node.configList("channels").isEmpty()
                        || node.configString("messageTemplate") == null || node.configString("messageTemplate").isBlank())
                    throw new BusinessException(400, "NODE_CONFIG_INVALID: 通知配置无效");
            }
            default -> { }
        }
    }

    /** Preflight all template references, including mixed strings, before any risk result is fabricated. */
    private void validatePreviewTemplates(WorkflowNode node, VariableResolver resolver, List<String> warnings) {
        if (node.nodeType() == NodeType.SCRIPT_EXEC) {
            // Script parameters use whole-value references only; mixed templates are literals.
            Map<String, String> parameters = stringMap(node.getConfig().get("parameters"));
            for (String value : parameters.values())
                expressionEvaluator.resolveTemplateValue(value, resolver, warnings::add);
            return;
        }
        List<String> templates = new ArrayList<>();
        for (String key : List.of("parameters", "inputs")) {
            Map<String, Object> values = node.configMap(key);
            if (values != null) for (Object value : values.values()) {
                if (!(value instanceof String text)) throw new BusinessException(400, "NODE_CONFIG_INVALID: 模板必须是字符串");
                templates.add(text);
            }
        }
        for (String key : List.of("userPrompt", "systemPrompt", "input", "messageTemplate", "title", "detailTemplate")) {
            String value = node.configString(key);
            if (value != null) templates.add(value);
        }
        for (String key : List.of("mappings", "outputs")) {
            List<Object> rows = node.configList(key);
            if (rows != null) for (Object row : rows) {
                if (!(row instanceof Map<?, ?> map) || !(map.get("value") instanceof String value))
                    throw new BusinessException(400, "NODE_CONFIG_INVALID: 映射必须包含字符串 value");
                templates.add(value);
            }
        }
        // Syntax pass first so missing upstream data cannot hide a malformed later template.
        for (String template : templates) expressionEvaluator.renderTemplate(template, Map.of(), path -> Optional.of("preview"), ignored -> {});
        for (String template : templates) expressionEvaluator.renderTemplate(template, Map.of(), resolver, warnings::add);
    }

    // ------------------------------------------------------------------
    // Preview script-exec through the six-step pipeline without dispatching (§2.4.3).
    // ------------------------------------------------------------------

    private WorkflowTestRunVO previewScriptExec(WorkflowNode node, VariableResolver resolver,
                                                List<String> warnings) {
        Map<String, Object> config = node.getConfig() == null ? Map.of() : node.getConfig();
        String script = node.configString("script");
        if (script == null || script.isBlank()) {
            throw new BusinessException(400, "WORKFLOW_PARAM_INVALID: script-exec 节点缺少 script");
        }
        Map<String, String> parameters = stringMap(config.get("parameters"));
        Set<String> rawParams = Set.copyOf(stringList(config.get("rawParams")));
        String riskPolicy = node.configString("riskPolicy", "block");

        // 1. Static checks
        for (String loose : ShellSafeRenderer.looseSlots(script)) {
            if (!ShellSafeRenderer.isWellFormedSlot(loose)) {
                throw new BusinessException(400, "PARAM_SLOT_MALFORMED: 占位符 " + loose
                        + " 不合规：NAME 必须匹配 ^[A-Z][A-Z0-9_]*$");
            }
        }
        for (String slot : ShellSafeRenderer.slotNames(script)) {
            if (!parameters.containsKey(slot)) {
                throw new BusinessException(400, "PARAM_MISSING: 缺少参数 " + slot + " 的取值");
            }
        }
        for (String rawSlot : ShellSafeRenderer.rawSlotNames(script)) {
            if (!rawParams.contains(rawSlot)) {
                throw new BusinessException(400, "PARAM_RAW_UNDECLARED: 占位符 {{" + rawSlot
                        + ":raw}} 未在 rawParams 中声明");
            }
        }

        // 2. Evaluate parameter expressions.
        Map<String, String> values = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : parameters.entrySet()) {
            try {
                values.put(entry.getKey(), expressionEvaluator.resolveTemplateValue(entry.getValue(),
                        resolver, warnings::add));
            } catch (ExpressionException e) {
                if (ExpressionException.REFERENCE_NOT_FOUND.equals(e.getCode())) throw e;
                throw new BusinessException(400, e.getCode() + ": 参数 " + entry.getKey()
                        + " 求值失败: " + e.getMessage());
            }
        }

        // 3. L1 value policy
        for (Map.Entry<String, String> entry : values.entrySet()) {
            if (WorkflowValuePolicy.check(entry.getKey(), entry.getValue(), rawParams.contains(entry.getKey()))
                    == WorkflowValuePolicy.ValueDisposition.REJECT) {
                throw new BusinessException(400, "PARAM_UNSAFE: 参数 " + entry.getKey()
                        + " 的值越出安全字符集（位置 "
                        + WorkflowValuePolicy.firstOffendingChar(entry.getValue()) + "）");
            }
        }

        // 4–5. Render quoted values (L2), then check substituted segments (L3).
        RenderResult rendered = ShellSafeRenderer.render(script, values, rawParams);
        String reject = SubstitutionGuard.rejectSubstitution(rendered.rendered(), rendered.valueRanges());
        if (reject != null) {
            throw new BusinessException(400, reject + ": 参数值渲染结果被 L3 拒绝");
        }

        // 6. Apply the same risk policy as ScriptExecNodeExecutor: reject BANNED and HIGH, and check riskPolicy for MEDIUM.
        RiskAssessment risk = riskEngine.assessScript(rendered.rendered());
        RiskLevel level = risk.getOverallRisk();
        List<String> matches = risk.getBannedMatches() == null ? List.of() : risk.getBannedMatches();
        if (level == RiskLevel.BANNED) {
            throw riskBlocked("WORKFLOW_RISK_BLOCKED", "脚本命中封禁模式；工作流派发审批绑定尚不可用",
                    level, matches, riskPolicy, node.getKey());
        }
        if (level == RiskLevel.HIGH) {
            throw riskBlocked("RISK_NEED_APPROVAL", "高风险工作流派发审批绑定尚不可用",
                    level, matches, riskPolicy, node.getKey());
        }
        if (level == RiskLevel.MEDIUM && !"allow_medium".equals(riskPolicy)) {
            throw riskBlocked("RISK_NEED_APPROVAL", "中风险脚本被 riskPolicy=" + riskPolicy
                            + " 拒绝；工作流派发审批绑定尚不可用",
                    level, matches, riskPolicy, node.getKey());
        }
        if (level == RiskLevel.MEDIUM) {
            warnings.add("预演未执行脚本；工作流派发审批绑定尚不可用，实际派发会被拒绝");
        }

        return WorkflowTestRunVO.builder()
                .nodeKey(node.getKey())
                .nodeType(NodeType.SCRIPT_EXEC.code())
                .status("ok")
                .riskLevel(level.name())
                .riskMatches(matches)
                .riskPolicy(riskPolicy)
                .renderedScript(sensitiveDataFilter.filter(rendered.rendered()))
                .resolvedParameters(masked(values))
                .targetAgentCount(countTargets(node))
                .warnings(filterWarnings(warnings))
                .build();
    }

    /** Apply SensitiveDataFilter before returning data. Use the shared *** mask (§6.7.1). */
    private List<String> filterWarnings(List<String> warnings) {
        if (warnings == null || warnings.isEmpty()) {
            return List.of();
        }
        return warnings.stream().map(sensitiveDataFilter::filter).distinct().toList();
    }

    private WorkflowTestRunVO previewCondition(WorkflowNode node, VariableResolver resolver) {
        String expression = node.configString("expression");
        if (expression == null || expression.isBlank()) {
            throw new BusinessException(400, "WORKFLOW_PARAM_INVALID: condition 节点缺少 expression");
        }
        boolean value;
        if (!expressionEvaluator.staticAnalyze(expression).isEmpty())
            throw new BusinessException(400, "EXPRESSION_SYNTAX: 条件表达式无效");
        try {
            value = expressionEvaluator.evaluate(expression, resolver);
        } catch (ExpressionException e) {
            if (ExpressionException.REFERENCE_NOT_FOUND.equals(e.getCode())) throw e;
            throw new BusinessException(400, e.getCode() + ": 条件求值失败: " + e.getMessage());
        }
        return WorkflowTestRunVO.builder()
                .nodeKey(node.getKey())
                .nodeType(NodeType.CONDITION.code())
                .status("ok")
                .riskMatches(List.of())
                .conditionResult(value)
                .warnings(List.of())
                .build();
    }

    private WorkflowTestRunVO previewNotify(WorkflowNode node) {
        return WorkflowTestRunVO.builder()
                .nodeKey(node.getKey())
                .nodeType(NodeType.NOTIFY.code())
                .status("incomplete")
                .riskMatches(List.of())
                .warnings(List.of("预演不外发通知，无法验证渠道交付"))
                .build();
    }

    /** For Start, preview the run.input.* values declared in definition.variables. */
    private WorkflowTestRunVO previewStart(WorkflowNode node, WorkflowDefinition def,
                                           VariableResolver resolver, List<String> warnings) {
        Map<String, String> resolved = new LinkedHashMap<>();
        if (def.getVariables() != null) {
            for (String key : def.getVariables().keySet()) {
                resolver.resolve("run.input." + key).ifPresent(value ->
                        resolved.put(key, ValueType.renderToString(value, warnings)));
            }
        }
        return WorkflowTestRunVO.builder()
                .nodeKey(node.getKey())
                .nodeType(NodeType.START.code())
                .status("ok")
                .riskLevel(RiskLevel.LOW.name())
                .riskMatches(List.of())
                .resolvedParameters(masked(resolved))
                .warnings(filterWarnings(warnings))
                .build();
    }

    /**
     * Preview Transform and End mappings without upstream execution. Keep unresolved
     * references as template text and warn so the user can see the intended mapping
     * without failing the entire preview.
     */
    private WorkflowTestRunVO previewMappings(WorkflowNode node, String configKey,
                                              VariableResolver resolver, List<String> warnings) {
        Map<String, String> resolved = new LinkedHashMap<>();
        List<Object> rows = node.configList(configKey);
        if (rows == null && node.nodeType() == NodeType.END) rows = List.of();
        if (rows == null) {
            throw new BusinessException(400, "NODE_CONFIG_INVALID: 节点缺少 " + configKey);
        } else {
            for (Object item : rows) {
                if (!(item instanceof Map<?, ?> row)) {
                    throw new BusinessException(400, "NODE_CONFIG_INVALID: 映射行必须是对象");
                }
                Object rawName = row.get("name");
                Object rawValue = row.get("value");
                if (!(rawName instanceof String name) || name.isBlank()
                        || !(rawValue instanceof String value)) {
                    throw new BusinessException(400, "NODE_CONFIG_INVALID: 映射缺少 name/value");
                }
                String trimmed = value.trim();
                java.util.regex.Matcher exact = EXACT_TEMPLATE.matcher(trimmed);
                try {
                    if (exact.matches()) {
                        String path = ExpressionEvaluator.normalizePath(exact.group(1).trim());
                        resolved.put(name, resolver.resolve(path)
                                .map(v -> ValueType.renderToString(v, warnings))
                                .orElseGet(() -> {
                                    throw new ExpressionException(ExpressionException.REFERENCE_NOT_FOUND, "预演引用不可用");
                                }));
                    } else {
                        resolved.put(name, expressionEvaluator.renderTemplate(trimmed, Map.of(),
                                resolver, warnings::add));
                    }
                } catch (ExpressionException e) {
                    throw e;
                }
            }
        }
        return WorkflowTestRunVO.builder()
                .nodeKey(node.getKey())
                .nodeType(node.nodeType().code())
                .status("ok")
                .riskLevel(RiskLevel.LOW.name())
                .riskMatches(List.of())
                .resolvedParameters(masked(resolved))
                .warnings(filterWarnings(warnings))
                .build();
    }

    /** Preview results can also contain credentials. Reuse SensitiveDataFilter to redact them before returning. */
    private Map<String, String> masked(Map<String, String> values) {
        if (values == null || values.isEmpty()) {
            return Map.of();
        }
        Map<String, String> result = new LinkedHashMap<>();
        values.forEach((key, value) -> result.put(key, sensitiveDataFilter.filter(value)));
        return result;
    }

    // ------------------------------------------------------------------
    // Internal helpers
    // ------------------------------------------------------------------

    /**
     * A 449 response contains only the risk level and matched patterns (B2 #13, C-9).
     * Do not return {@link RiskAssessment}: it includes the original {@code CommandRisk.command} text.
     */
    private WorkflowRiskBlockedException riskBlocked(String code, String message, RiskLevel level,
                                                     List<String> matches, String riskPolicy,
                                                     String nodeKey) {
        return new WorkflowRiskBlockedException(WorkflowRiskBlockedVO.builder()
                .code(code)
                .message(message)
                .riskLevel(level.name())
                .riskMatches(matches)
                .riskPolicy(riskPolicy)
                .nodeKey(nodeKey)
                .build());
    }

    /** Return only the target agent count. Check agent availability before actual dispatch. */
    private Integer countTargets(WorkflowNode node) {
        Map<String, Object> targets = node.configMap("targets");
        if (targets == null || targets.get("mode") == null) {
            return null;
        }
        String mode = String.valueOf(targets.get("mode"));
        try {
            return switch (mode) {
                case "explicit" -> {
                    List<String> ids = stringList(targets.get("agentIds"));
                    yield ids.size();
                }
                case "tag" -> tagService.getAgentIdsByTagIds(
                        longList(targets.get("tagIds"))).size();
                case "cluster" -> clusterService.getAgentIdsByClusterIds(
                        longList(targets.get("clusterIds"))).size();
                default -> null;
            };
        } catch (Exception e) {
            log.warn("试运行目标解析失败（按未知处理）: mode={} err={}", mode, e.getMessage());
            return null;
        }
    }

    private WorkflowDefinition loadDefinition(Long versionId, Long workflowId) {
        var version = versionRepository.findByIdAndWorkflowId(versionId, workflowId)
                .filter(v -> Boolean.TRUE.equals(v.getIsValid()))
                .orElseThrow(() -> new BusinessException(404, "WORKFLOW_NOT_FOUND: 已发布版本不存在"));
        String json = version.getDefinitionJson();
        try {
            return objectMapper.readValue(json, WorkflowDefinition.class);
        } catch (Exception e) {
            throw new BusinessException(500, "WORKFLOW_INTERNAL: 定义解析失败");
        }
    }

    private Map<String, Object> parseInput(String json) {
        if (json == null || json.isBlank()) {
            return Map.of();
        }
        try {
            Map<String, Object> parsed = objectMapper.copy().enable(com.fasterxml.jackson.core.JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                    .readerFor(new TypeReference<Map<String, Object>>() {})
                    .with(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readValue(json);
            if (parsed == null) throw new IllegalArgumentException("null input");
            return parsed;
        } catch (Exception e) {
            throw new BusinessException(400, "WORKFLOW_INPUT_INVALID: 保存的运行输入不是严格 JSON 对象");
        }
    }

    /** Read-only resolver for run.input.* and run metadata. No nodes.* values exist because upstream nodes were not executed. */
    private record RunInputResolver(WorkflowRun run, Workflow workflow, Map<String, Object> input)
            implements VariableResolver {

        @Override
        public Optional<Object> resolve(String path) {
            String normalized = com.easyshell.server.workflow.expression.ExpressionEvaluator
                    .normalizePath(path);
            String[] segments = normalized.split("\\.");
            if ("run".equals(segments[0])) {
                if (segments.length >= 3 && "input".equals(segments[1])) {
                    String rest = normalized.substring("run.input.".length());
                    try {
                        return Optional.ofNullable(ExpressionEvaluator.readJsonPath(new ObjectMapper().writeValueAsString(input), rest));
                    } catch (com.fasterxml.jackson.core.JsonProcessingException invalid) {
                        return Optional.empty();
                    }
                }
                if (segments.length == 2) {
                    return switch (segments[1]) {
                        case "id" -> Optional.of(run.getId());
                        case "workflowName" -> Optional.of(workflow.getName());
                        case "startedBy" -> Optional.of(String.valueOf(run.getStartedBy()));
                        case "triggerType" -> Optional.of(run.getTriggerType());
                        default -> Optional.empty();
                    };
                }
            }
            return Optional.empty();
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, String> stringMap(Object value) {
        if (value instanceof Map<?, ?> map) {
            Map<String, String> result = new LinkedHashMap<>();
            map.forEach((k, v) -> result.put(String.valueOf(k), v == null ? null : String.valueOf(v)));
            return result;
        }
        return Map.of();
    }

    private static List<Long> longList(Object value) {
        if (value instanceof List<?> list) {
            List<Long> result = new ArrayList<>();
            for (Object item : list) {
                if (item instanceof Number n) {
                    result.add(n.longValue());
                } else if (item instanceof String s && !s.isBlank()) {
                    try {
                        result.add(Long.valueOf(s.trim()));
                    } catch (NumberFormatException ignored) {
                        // Count targets here. The service layer validates invalid IDs.
                    }
                }
            }
            return result;
        }
        return List.of();
    }

    private static List<String> stringList(Object value) {
        if (value instanceof List<?> list) {
            List<String> result = new ArrayList<>();
            for (Object item : list) {
                if (item != null) {
                    result.add(String.valueOf(item));
                }
            }
            return result;
        }
        return List.of();
    }
}
