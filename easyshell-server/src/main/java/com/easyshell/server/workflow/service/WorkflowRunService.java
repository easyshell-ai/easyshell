package com.easyshell.server.workflow.service;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.entity.WorkflowRun;
import com.easyshell.server.model.entity.WorkflowVersion;
import com.easyshell.server.repository.WorkflowRepository;
import com.easyshell.server.repository.WorkflowRunRepository;
import com.easyshell.server.repository.WorkflowVersionRepository;
import com.easyshell.server.service.AuditLogService;
import com.easyshell.server.workflow.engine.WorkflowEngine;
import com.easyshell.server.workflow.engine.WorkflowRunAdmission;
import com.easyshell.server.workflow.model.ValueType;
import com.easyshell.server.workflow.model.VariableSpec;
import com.easyshell.server.workflow.model.WorkflowDefinition;
import com.easyshell.server.workflow.properties.WorkflowProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * 工作流触发与取消入口（纯逻辑层，Controller 后续只做参数绑定与权限注解）。
 *
 * <p>四件事：① 入参按 {@code definition.variables} 校验（类型系统 + 必填 + 默认值）；
 * ② {@code uk_wfr_idem(started_by, idempotency_key)} 幂等（重复触发返回 200 + 首个 runId）；
 * ③ 全局并发上限（超出的 run 置 queued，由扫描器泵回）；
 * ④ 提交 running 状态后 {@code submitDrive}——<b>立即返回，
 * drive 永远不跑在 HTTP 线程上</b>（§3.2.1）。</p>
 */
@Service
public class WorkflowRunService {

    private static final List<String> TERMINAL_RUN = List.of("succeeded", "failed", "cancelled", "timeout");

    private final WorkflowRepository workflowRepository;
    private final WorkflowVersionRepository versionRepository;
    private final WorkflowRunRepository runRepository;
    private final WorkflowEngine engine;
    private final WorkflowRunAdmission admission;
    private final AuditLogService auditLogService;
    private final WorkflowProperties properties;
    private final ObjectMapper objectMapper;
    @Autowired
    private WorkflowRunProvenanceService provenanceService;
    @Autowired
    private com.easyshell.server.security.LiteUserAccess users;

    public WorkflowRunService(WorkflowRepository workflowRepository,
                              WorkflowVersionRepository versionRepository,
                              WorkflowRunRepository runRepository,
                              WorkflowEngine engine,
                              AuditLogService auditLogService,
                              WorkflowProperties properties,
                              ObjectMapper objectMapper,
                              WorkflowRunAdmission admission) {
        this.workflowRepository = workflowRepository;
        this.versionRepository = versionRepository;
        this.runRepository = runRepository;
        this.engine = engine;
        this.auditLogService = auditLogService;
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.admission = admission;
    }

    /** Persist the admission decision before submitting a new run to the engine. */
    public WorkflowRun startRun(Long workflowId, Long versionId, Map<String, Object> input,
                                Long userId, String idempotencyKey, String triggerType) {
        String owner = ownerInstance();
        AdmissionResult result = admission.serialized(() ->
                admit(workflowId, versionId, input, userId, idempotencyKey, triggerType, owner));
        if (result.startDrive()) {
            engine.submitDrive(result.run());
        }
        return result.run();
    }

    private AdmissionResult admit(Long workflowId, Long versionId, Map<String, Object> input,
                                  Long userId, String idempotencyKey, String triggerType, String owner) {
        var actor = users.requireActive(userId);
        workflowRepository.findById(workflowId)
                .orElseThrow(() -> new BusinessException(404, "WORKFLOW_NOT_FOUND"));
        WorkflowVersion version = versionRepository.findByIdAndWorkflowId(versionId, workflowId)
                .orElseThrow(() -> new BusinessException(404, "WORKFLOW_NOT_FOUND"));
        if (!Boolean.TRUE.equals(version.getIsValid())) {
            throw new BusinessException(409, "NOT_PUBLISHED: 版本未发布或校验未通过");
        }

        WorkflowDefinition def = parseDefinition(version.getDefinitionJson());
        Map<String, Object> normalizedInput = validateInput(def, input, userId);

        // 幂等①：同 userId 同 key 已触发过 → 返回首个 run。
        // 必须排在最小间隔检查之前：客户端重试（网络超时/双击）带着同一个 key 再来，
        // 拿到的一定得是首个 run，而不是一条"触发过于频繁"——否则幂等对调用方不可观测。
        if (idempotencyKey != null && !idempotencyKey.isBlank()) {
            Optional<WorkflowRun> existing = runRepository.findByStartedByAndIdempotencyKey(userId, idempotencyKey);
            if (existing.isPresent()) {
                return new AdmissionResult(
                        replayOrConflict(existing.get(), workflowId, versionId, normalizedInput), false);
            }
        }

        // 同工作流触发最小间隔（§3.9 trigger.min-interval-sec）
        int minInterval = properties.getEngine().getMinTriggerIntervalSec();
        if (minInterval > 0) {
            List<WorkflowRun> recent = runRepository
                    .findByWorkflowIdOrderByCreatedAtDesc(workflowId, PageRequest.of(0, 1)).getContent();
            if (!recent.isEmpty()) {
                LocalDateTime last = recent.get(0).getStartedAt();
                if (last != null && last.plusSeconds(minInterval).isAfter(LocalDateTime.now())) {
                    throw new BusinessException(429, "WORKFLOW_CONCURRENCY_LIMIT: 同一工作流触发过于频繁");
                }
            }
        }

        WorkflowRun run = new WorkflowRun();
        run.setId("wfr_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16));
        run.setWorkflowId(workflowId);
        run.setVersionId(versionId);
        run.setVersionNo(version.getVersion());
        run.setTriggerType(triggerType == null || triggerType.isBlank() ? "manual" : triggerType);
        run.setStatus("pending");
        run.setCreatedAt(LocalDateTime.now());
        run.setStartedBy(userId);
        run.setIdempotencyKey(idempotencyKey);
        run.setInputJson(toJson(normalizedInput));
        run.setRiskSnapshotJson(version.getEstimatedRisk());
        run = runRepository.saveAndFlush(run);

        provenanceService.initialize(run, version);
        // 触发审计（五类高危事件之一，同步写）
        auditLogService.logSync(userId, actor.getUsername(), "WORKFLOW_RUN_TRIGGER", "workflow_run", run.getId(),
                "workflow=" + workflowId + ", version=" + versionId + ", trigger=" + run.getTriggerType(),
                null, "success");
        // A new run must leave this transaction running or queued. Give queued work precedence.
        boolean startDrive = admission.hasCapacity() && !runRepository.existsByStatusAndCancelRequestedFalse("queued");
        if (startDrive) {
            LocalDateTime startedAt = LocalDateTime.now();
            run.setStatus("running");
            run.setStartedAt(startedAt);
            run.setHeartbeatAt(startedAt);
            run.setOwnerInstance(owner);
        } else {
            run.setStatus("queued");
        }
        return new AdmissionResult(run, startDrive);
    }

    private record AdmissionResult(WorkflowRun run, boolean startDrive) {}

    /**
     * 幂等重放（§3.5 幂等① / §6.2 {@code IDEMPOTENCY_CONFLICT}）。
     *
     * <p>同 userId 同 key 重复触发返回<b>首个</b> run；但入参不同时绝不静默返回首个——
     * 那会让调用方以为"我这次的入参已经跑过了"，而实际上跑的是另一份入参。
     * 入参快照是规范化后写库的（{@code validateInput} 的输出），因此同一次入参的
     * 序列化结果逐字节稳定，可以直接比对。</p>
     */
    private WorkflowRun replayOrConflict(WorkflowRun first, Long workflowId, Long versionId,
                                         Map<String, Object> normalizedInput) {
        if (!Objects.equals(workflowId, first.getWorkflowId()) || !Objects.equals(versionId, first.getVersionId())
                || !toJson(normalizedInput).equals(first.getInputJson())) {
            throw new BusinessException(400,
                    "IDEMPOTENCY_CONFLICT: 同一幂等键已用于不同入参的触发，请更换幂等键");
        }
        return first;
    }

    /**
     * 取消运行（B10 强披露语义由 UI 承担；这里负责状态迁移、job 逻辑取消与审计）。
     */
    public void requestCancel(String runId, Long userId) {
        WorkflowRun run = runRepository.findById(runId).orElse(null);
        if (run == null) {
            throw new BusinessException(404, "RUN_NOT_FOUND");
        }
        if (TERMINAL_RUN.contains(run.getStatus())) {
            return;   // 幂等
        }
        engine.requestCancel(runId, userId);
    }

    // ------------------------------------------------------------------
    // 入参校验（§2.7 类型系统 + 四条报错硬规则）
    // ------------------------------------------------------------------

    private Map<String, Object> validateInput(WorkflowDefinition def, Map<String, Object> input, Long userId) {
        Map<String, Object> provided = input == null ? Map.of() : input;
        Map<String, Object> normalized = new LinkedHashMap<>();
        Map<String, VariableSpec> specs = def.getVariables() == null ? Map.of() : def.getVariables();

        for (String key : provided.keySet()) {
            if (!specs.containsKey(key)) {
                throw new BusinessException(400, "WORKFLOW_PARAM_INVALID: 未声明的入参 '" + key
                        + "'（服务端 schema 权威，未知字段一律拒绝）");
            }
        }
        for (Map.Entry<String, VariableSpec> entry : specs.entrySet()) {
            String name = entry.getKey();
            VariableSpec spec = entry.getValue();
            ValueType type = ValueType.fromSpec(spec.getType());
            if (type == null) {
                throw new BusinessException(400, "WORKFLOW_TYPE_MISMATCH: 变量 '" + name + "' 类型未知: "
                        + spec.getType());
            }
            java.util.List<String> options = spec.getOptions();
            boolean hasOptions = options != null && !options.isEmpty();
            if (hasOptions && type != ValueType.STRING) {
                // options 只对 string 有意义；静默忽略会让 UI 选择器与服务端校验口径分叉
                throw new BusinessException(400, "WORKFLOW_TYPE_MISMATCH: 变量 '" + name
                        + "' 声明了 options，但类型是 " + type.code() + "（options 仅支持 string）");
            }
            Object value = provided.get(name);
            if (value == null) {
                if (spec.getDefaultValue() != null) {
                    value = spec.getDefaultValue();
                } else if (Boolean.TRUE.equals(spec.getRequired())) {
                    throw new BusinessException(400, "WORKFLOW_PARAM_INVALID: 缺少必填入参 '" + name + "'");
                } else {
                    continue;
                }
            }
            String mismatch = type.validate(value);
            if (mismatch != null) {
                throw new BusinessException(400, "WORKFLOW_TYPE_MISMATCH\n"
                        + "  runId: -  nodeKey: -  attempt: -  field: run.input." + name + "\n"
                        + "  expected: " + type.code() + "    actual: " + ValueType.describe(value) + "\n"
                        + "  hint: 触发入参类型与声明不符（" + mismatch + "）");
            }
            if (hasOptions && value instanceof String text && !options.contains(text)) {
                throw new BusinessException(400, "WORKFLOW_PARAM_INVALID: 入参 '" + name + "' 的值 '"
                        + (text.length() > 64 ? text.substring(0, 64) + "..." : text)
                        + "' 不在可选值 " + options + " 中");
            }
            normalized.put(name, type.normalize(value));
        }
        return normalized;
    }

    // ------------------------------------------------------------------

    private Map<String, Object> parseInput(String json) {
        try {
            return objectMapper.readValue(json, new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() {
            });
        } catch (Exception e) {
            return Map.of();
        }
    }

    private WorkflowDefinition parseDefinition(String json) {
        try {
            return objectMapper.readValue(json, WorkflowDefinition.class);
        } catch (Exception e) {
            throw new BusinessException(500, "WORKFLOW_INTERNAL: 定义解析失败");
        }
    }

    private String toJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value == null ? Map.of() : value);
        } catch (Exception e) {
            return "{}";
        }
    }

    /** 单执行者标识（M1 不支持多实例，G-20：ownerInstance 用于启动自检） */
    private String ownerInstance() {
        try {
            return java.net.InetAddress.getLocalHost().getHostName();
        } catch (Exception e) {
            return "unknown";
        }
    }
}
