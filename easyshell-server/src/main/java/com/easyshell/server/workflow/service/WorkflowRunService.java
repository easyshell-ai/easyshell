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
 * Triggers and cancels workflow runs after the controller binds the request and checks access.
 *
 * <p>Validate inputs against {@code definition.variables}, then admit runs under the
 * shared database lock. A repeated user/key pair returns the original run when the
 * workflow, version and inputs match. Runs above the global concurrency limit stay
 * queued for the scanner. Submit admitted runs to the engine only after commit;
 * execution does not run on the HTTP thread (§3.2.1).</p>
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

        // Return the first run for an already used key belonging to the same user.
        // Check the key before applying the minimum interval, so client retries after a timeout
        // or double-click still return the original run instead of a rate-limit error.
        if (idempotencyKey != null && !idempotencyKey.isBlank()) {
            Optional<WorkflowRun> existing = runRepository.findByStartedByAndIdempotencyKey(userId, idempotencyKey);
            if (existing.isPresent()) {
                return new AdmissionResult(
                        replayOrConflict(existing.get(), workflowId, versionId, normalizedInput), false);
            }
        }

        // Minimum interval between triggers for the same workflow (§3.9, trigger.min-interval-sec).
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
        /**
     * Validate input, create the run, seed variables, conditionally start it, and submit it to the engine.
     *
     * <p>Register {@code submitDrive} for afterCommit so the engine thread can see
     * the committed run. Never run the workflow driver on the HTTP thread (§3.2.1).</p>
     *
     * @return the admitted run, with status running or queued
     */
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
     * Replay an idempotent trigger, or report IDEMPOTENCY_CONFLICT (§3.5 and §6.2).
     *
     * <p>Return the first run for the same user and key only if inputs match. A
     * different payload must not be presented as already executed. Store the
     * normalized input snapshot from {@code validateInput} so it can be compared byte for byte.</p>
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
     * Cancel the run, mark dispatched jobs logically cancelled, and audit the transition. The UI discloses the cancellation semantics (B10).
     */
    public void requestCancel(String runId, Long userId) {
        WorkflowRun run = runRepository.findById(runId).orElse(null);
        if (run == null) {
            throw new BusinessException(404, "RUN_NOT_FOUND");
        }
        if (TERMINAL_RUN.contains(run.getStatus())) {
            return;   // Idempotency
        }
        engine.requestCancel(runId, userId);
    }

    // ------------------------------------------------------------------
    // Validate inputs against the type system and four error rules in §2.7.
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
                // options apply only to strings. Reject their use on other types so the editor and server do not disagree.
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

    /** Identifier of the single executor. M1 has no multi-instance support; ownerInstance supports startup checks (G-20). */
    private String ownerInstance() {
        try {
            return java.net.InetAddress.getLocalHost().getHostName();
        } catch (Exception e) {
            return "unknown";
        }
    }
}
