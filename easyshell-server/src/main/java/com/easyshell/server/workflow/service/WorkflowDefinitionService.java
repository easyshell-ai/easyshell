package com.easyshell.server.workflow.service;

import com.easyshell.server.ai.risk.CommandRiskEngine;
import com.easyshell.server.ai.risk.RiskLevel;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.common.exception.WorkflowValidationFailedException;
import com.easyshell.server.common.exception.WorkflowVersionConflictException;
import com.easyshell.server.model.dto.WorkflowCreateRequest;
import com.easyshell.server.model.dto.WorkflowDraftSaveRequest;
import com.easyshell.server.model.dto.WorkflowPublishRequest;
import com.easyshell.server.model.dto.WorkflowUpdateRequest;
import com.easyshell.server.model.entity.Workflow;
import com.easyshell.server.model.entity.WorkflowVersion;
import com.easyshell.server.model.entity.Script;
import com.easyshell.server.model.vo.WorkflowDetailVO;
import com.easyshell.server.model.vo.WorkflowValidateResultVO;
import com.easyshell.server.model.vo.WorkflowVersionConflictVO;
import com.easyshell.server.model.vo.WorkflowVersionDetailVO;
import com.easyshell.server.model.vo.WorkflowVersionVO;
import com.easyshell.server.repository.WorkflowRepository;
import com.easyshell.server.repository.WorkflowVersionRepository;
import com.easyshell.server.security.ScriptAccess;
import com.easyshell.server.security.AuditUsers;
import com.easyshell.server.service.AuditLogService;
import com.easyshell.server.workflow.engine.NodeExecutor;
import com.easyshell.server.workflow.engine.NodeExecutorRegistry;
import com.easyshell.server.workflow.graph.DagValidator;
import com.easyshell.server.workflow.graph.ValidationIssue;
import com.easyshell.server.workflow.model.NodeType;
import com.easyshell.server.workflow.model.WorkflowDefinition;
import com.easyshell.server.workflow.model.WorkflowNode;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

/**
 * Manage workflow metadata, drafts, versions, validation, and publication (§6.1).
 *
 * <p>The controller checks access with {@code WorkflowAccess} before calling this
 * service. This service performs the already-authorized operations, like
 * {@code TaskServiceImpl}.</p>
 *
 * <p>Each workflow's current draft is the highest unpublished version. Publication
 * makes the row immutable and sets its publication metadata. Later edits create
 * a new draft. A published row's {@code definition_sha256} never changes and is
 * the recorded execution fingerprint (§7.2.1).</p>
 */
@Slf4j
@Service
public class WorkflowDefinitionService {

    /** Limit estimated-risk matches to a bounded list of patterns. */
    private static final int MAX_RISK_MATCHES = 20;

    private final WorkflowRepository workflowRepository;
    private final WorkflowVersionRepository versionRepository;
    private final ScriptAccess scriptAccess;
    private final DagValidator dagValidator;
    private final NodeExecutorRegistry nodeExecutorRegistry;
    private final CommandRiskEngine riskEngine;
    private final AuditLogService auditLogService;
    private final ObjectMapper objectMapper;

    /** Use an explicit REQUIRED transaction so publication commits or rolls back as a unit. */
    private final TransactionTemplate transactionTemplate;

    public WorkflowDefinitionService(WorkflowRepository workflowRepository,
                                     WorkflowVersionRepository versionRepository,
                                     ScriptAccess scriptAccess,
                                     DagValidator dagValidator,
                                     NodeExecutorRegistry nodeExecutorRegistry,
                                     CommandRiskEngine riskEngine,
                                     AuditLogService auditLogService,
                                     ObjectMapper objectMapper,
                                     PlatformTransactionManager transactionManager) {
        this.workflowRepository = workflowRepository;
        this.versionRepository = versionRepository;
        this.scriptAccess = scriptAccess;
        this.dagValidator = dagValidator;
        this.nodeExecutorRegistry = nodeExecutorRegistry;
        this.riskEngine = riskEngine;
        this.auditLogService = auditLogService;
        this.objectMapper = objectMapper;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
    }

    // ------------------------------------------------------------------
    // Workflow metadata (§6.1: POST / and PUT or DELETE /{id})
    // ------------------------------------------------------------------

    /**
     * Page through all workflows (§6.1 GET /page). Admin in the method name is historical and does not indicate an authorization check.
     *
     * @param status optional status filter
     * @param keyword optional partial name match from the list search field
     * @param category optional exact category match
     */
    public Page<Workflow> pageForAdmin(String status, String keyword, String category, Pageable pageable) {
        Page<Workflow> page = workflowRepository.pageForAdmin(blankToNull(status), blankToNull(keyword),
                blankToNull(category), pageable);
        fillCurrentVersions(page.getContent());
        return page;
    }

    /** Legacy owner-filtered listing, retained for compatibility. The controller does not use it to authorize endpoints. */
    public Page<Workflow> pageForUser(String status, String keyword, String category, Long userId,
                                      Pageable pageable) {
        Page<Workflow> page = workflowRepository.pageForUser(blankToNull(status), userId, blankToNull(keyword),
                blankToNull(category), pageable);
        fillCurrentVersions(page.getContent());
        return page;
    }

    /**
     * Populate {@code currentVersion} for the list's version display, which shows
     * values such as v3 instead of the row ID from {@code current_version_id}.
     *
     * <p>The field is {@code @Transient}. Fetch ID/version projections in one IN
     * query without loading the MEDIUMTEXT definitions or issuing per-row queries.</p>
     */
    private void fillCurrentVersions(List<Workflow> workflows) {
        List<Long> versionIds = workflows.stream()
                .map(Workflow::getCurrentVersionId)
                .filter(java.util.Objects::nonNull)
                .distinct()
                .toList();
        if (versionIds.isEmpty()) {
            return;
        }
        Map<Long, Integer> versionById = new java.util.HashMap<>();
        for (Object[] row : versionRepository.findIdAndVersionByIdIn(versionIds)) {
            versionById.put((Long) row[0], (Integer) row[1]);
        }
        for (Workflow workflow : workflows) {
            Integer version = versionById.get(workflow.getCurrentVersionId());
            if (version != null) {
                workflow.setCurrentVersion(version);
            }
        }
    }

    public Workflow create(WorkflowCreateRequest request, Long userId, Authentication auth,
                           String ip) {
        Workflow workflow = new Workflow();
        workflow.setName(request.getName());
        workflow.setDescription(request.getDescription());
        workflow.setCategory(request.getCategory());
        workflow.setVisibility(normalizeVisibility(request.getVisibility()));
        workflow.setStatus("draft");
        workflow.setCreatedBy(userId);
        workflow = workflowRepository.save(workflow);

        logDraftSuccessAfterCommit(userId, auth, "WORKFLOW_CREATE", workflow.getId(),
                "name=" + workflow.getName(), ip);
        fillCurrentVersions(List.of(workflow));
        return workflow;
    }

    public Workflow updateMeta(Long workflowId, WorkflowUpdateRequest request, Long userId,
                               Authentication auth, String ip) {
        Workflow workflow = workflowRepository.findById(workflowId)
                .orElseThrow(() -> new BusinessException(404, "WORKFLOW_NOT_FOUND: 工作流不存在"));
        if (request.getName() != null && !request.getName().isBlank()) {
            workflow.setName(request.getName());
        }
        if (request.getDescription() != null) {
            workflow.setDescription(request.getDescription());
        }
        if (request.getCategory() != null) {
            workflow.setCategory(request.getCategory());
        }
        if (request.getVisibility() != null && !request.getVisibility().isBlank()) {
            workflow.setVisibility(normalizeVisibility(request.getVisibility()));
        }
        workflow = workflowRepository.save(workflow);

        auditLogService.log(userId, AuditUsers.name(auth), "WORKFLOW_UPDATE", "workflow",
                String.valueOf(workflowId), "meta updated", ip, "success");
        fillCurrentVersions(List.of(workflow));
        return workflow;
    }

    /** Archive rather than physically delete workflows so run history remains traceable (G-18). */
    public Workflow archive(Long workflowId, Long userId, Authentication auth, String ip) {
        Workflow workflow = workflowRepository.findById(workflowId)
                .orElseThrow(() -> new BusinessException(404, "WORKFLOW_NOT_FOUND: 工作流不存在"));
        if (!"archived".equals(workflow.getStatus())) {
            workflow.setStatus("archived");
            workflow = workflowRepository.save(workflow);
            auditLogService.log(userId, AuditUsers.name(auth), "WORKFLOW_ARCHIVE", "workflow",
                    String.valueOf(workflowId), "soft delete -> archived", ip, "success");
        }
        fillCurrentVersions(List.of(workflow));
        return workflow;
    }

    // ------------------------------------------------------------------
    // Read versions (§6.1: GET /{id}/versions and GET /{id}/versions/{versionId}).
    // ------------------------------------------------------------------

    public List<WorkflowVersionVO> listVersions(Long workflowId) {
        return versionRepository.findByWorkflowIdOrderByVersionDesc(workflowId).stream()
                .map(WorkflowVersionVO::from)
                .toList();
    }

    /** Return a flat version summary with its decoded definition object. */
    public WorkflowVersionDetailVO versionDefinition(Long workflowId, Long versionId) {
        WorkflowVersion version = versionRepository.findByIdAndWorkflowId(versionId, workflowId)
                .orElseThrow(() -> new BusinessException(404, "WORKFLOW_NOT_FOUND: 版本不存在"));
        return detailOf(version);
    }

    /**
     * Decode {@code definition_json} as stored; the schema already rejects unknown
     * fields on input. Share this conversion across draft saves, version details,
     * and workflow details so all three return the same version shape.
     */
    public WorkflowVersionDetailVO detailOf(WorkflowVersion version) {
        return WorkflowVersionDetailVO.from(version, readTree(version.getDefinitionJson()));
    }

    /**
     * Return workflow metadata, versions, and the current draft for the initial editor load (§6.1 GET /{id}).
     *
     * <p>The draft is null when no unpublished version exists, such as after publishing
     * and before editing again (G-14).</p>
     */
    public WorkflowDetailVO detail(Long workflowId) {
        Workflow workflow = workflowRepository.findById(workflowId)
                .orElseThrow(() -> new BusinessException(404, "WORKFLOW_NOT_FOUND: 工作流不存在"));
        fillCurrentVersions(List.of(workflow));
        WorkflowVersionDetailVO draft = versionRepository
                .findFirstByWorkflowIdAndIsValidFalseOrderByVersionDesc(workflowId)
                .map(this::detailOf)
                .orElse(null);
        return new WorkflowDetailVO(workflow, listVersions(workflowId), draft);
    }

    // ------------------------------------------------------------------
    // Save drafts through PUT /{id}/versions/draft with optimistic locking and three conflict choices (§6.1).
    // ------------------------------------------------------------------

    /**
     * Save a draft.
     *
     * @return the saved row, with the updated baseVersion that the client must send back next time
     * @throws WorkflowVersionConflictException if onConflict is reject and the baseVersion is stale (HTTP 409)
     */
    public WorkflowVersion saveDraft(Long workflowId, WorkflowDraftSaveRequest request, Long userId,
                                     Authentication auth, String ip) {
        return transactionTemplate.execute(status ->
                saveDraftInTransaction(workflowId, request, userId, auth, ip));
    }

    private WorkflowVersion saveDraftInTransaction(Long workflowId, WorkflowDraftSaveRequest request,
                                                   Long userId, Authentication auth, String ip) {
        WorkflowDefinition definition = parseDefinition(request.getDefinition());
        Workflow workflow = lockWorkflow(workflowId);
        List<WorkflowVersion> drafts = versionRepository.lockDrafts(workflowId);
        String definitionJson = writeDefinition(definition);
        String sha256 = sha256Hex(definitionJson);
        String changelog = request.getChangelog();
        String onConflict = request.getOnConflict() == null || request.getOnConflict().isBlank()
                ? "reject" : request.getOnConflict().trim().toLowerCase(java.util.Locale.ROOT);
        if (!Set.of("reject", "overwrite", "copy").contains(onConflict)) {
            throw new BusinessException(400, "WORKFLOW_PARAM_INVALID: onConflict 必须是 reject / overwrite / copy");
        }

        Optional<WorkflowVersion> currentDraft = drafts.stream().findFirst();

        // Creating the first draft requires an explicit expectation that no draft exists. Do not infer it from a legacy request.
        if (currentDraft.isEmpty()) {
            if (!Boolean.TRUE.equals(request.getExpectedAbsent()) || !Integer.valueOf(0).equals(request.getBaseVersion())
                    || request.getDraftId() != null || request.getDefinitionSha256() != null
                    || !"reject".equals(onConflict)) {
                throw new WorkflowVersionConflictException(WorkflowVersionConflictVO.noDraft());
            }
            WorkflowVersion draft = new WorkflowVersion();
            draft.setWorkflowId(workflowId);
            draft.setVersion(nextVersion(workflowId));
            draft.setBaseVersion(0);
            draft.setDefinitionJson(definitionJson);
            draft.setDefinitionSha256(sha256);
            draft.setChangelog(changelog);
            draft.setIsValid(false);
            draft = versionRepository.save(draft);
            logDraftSuccessAfterCommit(userId, auth, "WORKFLOW_UPDATE", workflowId,
                    "draft created version=" + draft.getVersion(), ip);
            return draft;
        }

        WorkflowVersion draft = currentDraft.get();

        // Save a copy without overwriting any row. The source must be an unpublished draft of this workflow; its snapshot may be older.
        // The copy becomes current because it has the highest version number. Keep the original row.
        if ("copy".equals(onConflict)) {
            if (Boolean.TRUE.equals(request.getExpectedAbsent()) || request.getDraftId() == null
                    || request.getBaseVersion() == null || request.getDefinitionSha256() == null
                    || request.getDefinitionSha256().isBlank()
                    || drafts.stream().noneMatch(source -> source.getId().equals(request.getDraftId()))) {
                throw new WorkflowVersionConflictException(
                        WorkflowVersionConflictVO.currentDraft(draft.getBaseVersion(), draft.getId(),
                                draft.getDefinitionSha256()));
            }
            WorkflowVersion copy = new WorkflowVersion();
            copy.setWorkflowId(workflowId);
            copy.setVersion(nextVersion(workflowId));
            copy.setBaseVersion(0);
            copy.setDefinitionJson(definitionJson);
            copy.setDefinitionSha256(sha256);
            copy.setChangelog(changelog);
            copy.setIsValid(false);
            copy = versionRepository.save(copy);
            logDraftSuccessAfterCommit(userId, auth, "WORKFLOW_UPDATE", workflowId,
                    "draft copied as version=" + copy.getVersion(), ip);
            return copy;
        }

        if (Boolean.TRUE.equals(request.getExpectedAbsent()) || request.getDraftId() == null
                || request.getBaseVersion() == null || request.getDefinitionSha256() == null
                || !request.getDraftId().equals(draft.getId())
                || !request.getBaseVersion().equals(draft.getBaseVersion())
                || !request.getDefinitionSha256().equals(draft.getDefinitionSha256())) {
            throw new WorkflowVersionConflictException(
                    WorkflowVersionConflictVO.currentDraft(draft.getBaseVersion(), draft.getId(),
                            draft.getDefinitionSha256()));
        }

        int updated = versionRepository.saveDraftIfBaseVersionMatches(draft.getId(), definitionJson, sha256,
                changelog, request.getBaseVersion(), request.getDefinitionSha256());
        if (updated == 0) {
            // Bulk update clears the persistence context; re-read under lock rather than return a stale token.
            List<WorkflowVersion> latest = versionRepository.lockDrafts(workflowId);
            WorkflowVersionConflictVO conflict = latest.isEmpty() ? WorkflowVersionConflictVO.noDraft()
                    : WorkflowVersionConflictVO.currentDraft(latest.get(0).getBaseVersion(), latest.get(0).getId(),
                            latest.get(0).getDefinitionSha256());
            throw new WorkflowVersionConflictException(conflict);
        }
        if ("overwrite".equals(onConflict)) {
            auditLogService.logSync(userId, AuditUsers.name(auth), "WORKFLOW_OVERWRITE", "workflow",
                    String.valueOf(workflowId),
                    "draft version=" + draft.getVersion() + " overwritten, baseVersion=" + draft.getBaseVersion(),
                    ip, "success");
        } else {
            logDraftSuccessAfterCommit(userId, auth, "WORKFLOW_UPDATE", workflowId,
                    "draft saved version=" + draft.getVersion(), ip);
        }
        return versionRepository.findById(draft.getId()).orElseThrow();
    }

    // ------------------------------------------------------------------
    // Validation and publication (§6.1: POST /{id}/validate and POST /{id}/publish)
    // ------------------------------------------------------------------

    /** Run both DagValidator structural checks and node-executor configuration checks. */
    public WorkflowValidateResultVO validate(JsonNode definitionNode) {
        WorkflowDefinition definition = parseDefinition(definitionNode);
        ValidationIssue.Sink sink = new ValidationIssue.Sink();
        validateDefinition(definition, sink);
        if (definition.getNodes() != null) {
            definition.getNodes().stream().filter(n -> n.nodeType() == NodeType.SCRIPT_EXEC
                    && n.getConfig() != null && n.getConfig().containsKey("scriptSource"))
                    .forEach(n -> sink.warning("SCRIPT_SOURCE_UNVERIFIED",
                            "脚本来源和内容尚未验证；风险估算仅基于客户端内容，发布时重新验证", n.getKey()));
        }
        RiskSummary risk = assessEstimatedRisk(definition);
        return WorkflowValidateResultVO.builder()
                .valid(!sink.hasError())
                .issues(sink.issues().stream().map(WorkflowValidateResultVO.ValidationIssue::from).toList())
                .estimatedRisk(risk.level().name())
                .riskMatches(risk.matches())
                .build();
    }

    /**
     * Reject validation errors with 422 and an issues array. On success, make the
     * draft immutable and update {@code workflow.current_version_id}.
     *
     * <p>WORKFLOW_PUBLISH is one of the five high-risk audit events (C-13). Use
     * synchronous {@code logSync}; a failed audit write fails publication.</p>
     */
    public WorkflowVersion publish(Long workflowId, WorkflowPublishRequest request, Long userId, Authentication auth,
                                   String ip) {
        return transactionTemplate.execute(status -> {
        Workflow lockedWorkflow = lockWorkflow(workflowId);
        List<WorkflowVersion> drafts = versionRepository.lockDrafts(workflowId);
        WorkflowVersion draft = drafts.stream().findFirst()
                .orElseThrow(() -> new BusinessException(409,
                        "VERSION_CONFLICT: 没有可发布的草稿，请重新校验"));

        if (request == null || request.getDraftId() == null || request.getBaseVersion() == null
                || request.getDefinitionSha256() == null
                || !java.util.Objects.equals(request.getDraftId(), draft.getId())
                || !java.util.Objects.equals(request.getBaseVersion(), draft.getBaseVersion())
                || !request.getDefinitionSha256().equals(draft.getDefinitionSha256())) {
            throw new BusinessException(409, "VERSION_CONFLICT: 草稿已更改或发布，请重新校验");
        }

        WorkflowDefinition definition = parseDefinitionNode(draft.getDefinitionJson());
        if (!sha256Hex(draft.getDefinitionJson()).equals(draft.getDefinitionSha256())) {
            throw new BusinessException(409, "VERSION_CONFLICT: 草稿摘要不匹配");
        }
        freezeScripts(definition, userId);
        String frozenJson = writeDefinition(definition);
        String frozenHash = sha256Hex(frozenJson);
        ValidationIssue.Sink sink = new ValidationIssue.Sink();
        validateDefinition(definition, sink);
        RiskSummary risk = assessEstimatedRisk(definition);
        if (sink.hasError()) {
            throw new WorkflowValidationFailedException(WorkflowValidateResultVO.builder()
                    .valid(false)
                    .issues(sink.issues().stream()
                            .map(WorkflowValidateResultVO.ValidationIssue::from).toList())
                    .estimatedRisk(risk.level().name())
                    .riskMatches(risk.matches())
                    .build());
        }
        String changelog = request.getChangelog();
        String publishedChangelog = changelog != null && !changelog.isBlank() ? changelog : draft.getChangelog();

        LocalDateTime publishedAt = LocalDateTime.now();
            int published = versionRepository.publishValidatedDraftAtomically(draft.getId(), publishedAt,
                    userId, risk.level().name(), publishedChangelog, draft.getBaseVersion(),
                    draft.getDefinitionSha256(), frozenJson, frozenHash);
            if (published == 0) {
                throw new BusinessException(409, "VERSION_CONFLICT: 草稿已更改或发布，请重新校验");
            }
            if (workflowRepository.updateCurrentVersionAtomically(workflowId, draft.getId()) != 1) {
                throw new BusinessException(404, "WORKFLOW_NOT_FOUND: 工作流不存在");
            }
            // The bulk update holds the workflow row lock until commit. The previous CAS
            // cleared the persistence context, so this read cannot return a stale pointer.
            Workflow workflow = workflowRepository.findById(workflowId).orElseThrow();
            if (!"published".equals(workflow.getStatus())) {
                workflow.setStatus("published");
                workflowRepository.save(workflow);
            }
            auditLogService.logSync(userId, AuditUsers.name(auth), "WORKFLOW_PUBLISH", "workflow",
                    String.valueOf(workflowId),
                    "version=" + draft.getVersion() + ", sha256=" + frozenHash
                            + ", estimatedRisk=" + risk.level().name()
                            + ", matches=" + String.join(",", risk.matches()),
                    ip, "success");
            return versionRepository.findById(draft.getId()).orElseThrow();
        });
    }

    private Workflow lockWorkflow(Long workflowId) {
        return versionRepository.lockWorkflow(workflowId)
                .orElseThrow(() -> new BusinessException(404, "WORKFLOW_NOT_FOUND: 工作流不存在"));
    }

    private void freezeScripts(WorkflowDefinition definition, Long userId) {
        if (definition.getNodes() == null) return;
        record ScriptReference(WorkflowNode node, long id, int version, Object hash) {}
        List<ScriptReference> references = new ArrayList<>();
        Set<Long> ids = new TreeSet<>();
        for (WorkflowNode node : definition.getNodes()) {
            if (node.nodeType() != NodeType.SCRIPT_EXEC || node.getConfig() == null
                    || !node.getConfig().containsKey("scriptSource")) continue;
            Object raw = node.getConfig().get("scriptSource");
            if (!(raw instanceof Map<?, ?> source) || !"library-v1".equals(source.get("kind"))) {
                throw new BusinessException(400, "SCRIPT_SOURCE_INVALID: 不支持的脚本来源");
            }
            Object idValue = source.get("scriptId");
            Object versionValue = source.get("version");
            Object hashValue = source.get("sha256");
            long id;
            int version;
            try {
                id = Long.parseLong(String.valueOf(idValue));
                version = Integer.parseInt(String.valueOf(versionValue));
                if (id <= 0 || version <= 0 || !(hashValue instanceof String hash)
                        || !hash.matches("[0-9a-f]{64}")) throw new IllegalArgumentException();
            } catch (RuntimeException ex) {
                throw new BusinessException(400, "SCRIPT_SOURCE_INVALID: 脚本来源参数无效");
            }
            references.add(new ScriptReference(node, id, version, hashValue));
            ids.add(id);
        }
        Map<Long, Script> scripts = new HashMap<>();
        for (Long id : ids) {
            scripts.put(id, scriptAccess.requireReadForSnapshot(userId, id));
        }
        for (ScriptReference reference : references) {
            WorkflowNode node = reference.node();
            long id = reference.id();
            int version = reference.version();
            Object hashValue = reference.hash();
            Script script = scripts.get(id);
            String hash = script.getContent() == null ? "" : sha256Hex(script.getContent());
            if (!("shell".equals(script.getScriptType()) || "bash".equals(script.getScriptType())) || !java.util.Objects.equals(version, script.getVersion())
                    || !hash.equals(hashValue)) {
                throw new BusinessException(409, "SCRIPT_SOURCE_CHANGED: 脚本不可用或已变更");
            }
            Object supplied = node.getConfig().get("script");
            if (supplied != null && !script.getContent().equals(supplied)) {
                throw new BusinessException(409, "SCRIPT_SOURCE_CHANGED: 脚本内容不匹配");
            }
            node.getConfig().put("script", script.getContent());
            node.getConfig().put("scriptType", script.getScriptType());
            node.getConfig().put("scriptSource", Map.of("kind", "library-v1", "scriptId", id,
                    "version", version, "sha256", hash));
        }
    }

    // ------------------------------------------------------------------
    // Internal helpers
    // ------------------------------------------------------------------

    /** Schedule the ordinary draft success audit only after the outermost transaction commits, so an outer REQUIRED rollback cannot leave a success record. */
    private void logDraftSuccessAfterCommit(Long userId, Authentication auth, String action,
                                            Long workflowId, String detail, String ip) {
        String username = AuditUsers.name(auth);
        Runnable audit = () -> {
            try {
                auditLogService.log(userId, username, action, "workflow",
                        String.valueOf(workflowId), detail, ip, "success");
            } catch (RuntimeException ignored) {
                // Deliver the ordinary success audit on a best-effort basis. Failure to enqueue it cannot undo an already committed save.
                // An executor exception may contain sensitive data. Omit the exception, its message, and event content from output.
                log.warn("Workflow draft success audit submission failed");
            }
        };
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    audit.run();
                }
            });
        } else {
            // Without an outer transaction for create, repository.save has already finished its own transaction.
            audit.run();
        }
    }

    /**
     * Use the same publish checks for graph structure and each known node's configuration.
     *
     * <p>Report {@code NODE_EXECUTOR_MISSING} when an enum type has no registered
     * executor; otherwise an invalid definition could publish and fail later with
     * NODE_TYPE_UNKNOWN in {@code runNode}.</p>
     */
    private void validateDefinition(WorkflowDefinition definition, ValidationIssue.Sink sink) {
        dagValidator.validate(definition, sink);
        if (definition.getNodes() == null) {
            return;
        }
        for (WorkflowNode node : definition.getNodes()) {
            if (node.nodeType() == null) {
                continue;   // DagValidator already reports unknown node types.
            }
            NodeExecutor executor = nodeExecutorRegistry.executorFor(node.nodeType());
            if (executor == null) {
                sink.error("NODE_EXECUTOR_MISSING",
                        "节点类型 " + node.nodeType().code() + " 没有注册执行器（节点 " + node.getKey() + "）",
                        node.getKey());
                continue;
            }
            executor.validate(node, definition, sink);
        }
    }

    /** Estimate risk before interpolation. estimated_risk is the highest assessment across script-exec nodes (G-16). */
    private RiskSummary assessEstimatedRisk(WorkflowDefinition definition) {
        RiskLevel max = RiskLevel.LOW;
        Set<String> matches = new LinkedHashSet<>();
        List<WorkflowNode> nodes = definition.getNodes() == null ? List.of() : definition.getNodes();
        for (WorkflowNode node : nodes) {
            if (node.nodeType() != NodeType.SCRIPT_EXEC) {
                continue;
            }
            String script = node.configString("script");
            if (script == null || script.isBlank()) {
                continue;   // The validator reports a missing script; it does not increase the estimated risk here.
            }
            var assessment = riskEngine.assessScript(script);
            if (assessment.getOverallRisk().getLevel() > max.getLevel()) {
                max = assessment.getOverallRisk();
            }
            if (assessment.getBannedMatches() != null) {
                matches.addAll(assessment.getBannedMatches());
            }
        }
        List<String> capped = matches.size() > MAX_RISK_MATCHES
                ? new ArrayList<>(matches).subList(0, MAX_RISK_MATCHES) : new ArrayList<>(matches);
        return new RiskSummary(max, capped);
    }

    private record RiskSummary(RiskLevel level, List<String> matches) {
    }

    private int nextVersion(Long workflowId) {
        return versionRepository.findMaxVersion(workflowId) + 1;
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    private static String normalizeVisibility(String visibility) {
        return "public".equalsIgnoreCase(visibility) ? "public" : "private";
    }

    private WorkflowDefinition parseDefinition(JsonNode node) {
        if (node == null || node.isNull()) {
            throw new BusinessException(400, "WORKFLOW_PARAM_INVALID: definition 不能为空");
        }
        try {
            return objectMapper.treeToValue(node, WorkflowDefinition.class);
        } catch (Exception e) {
            // The server schema rejects unknown fields and type mismatches with HTTP 400, not 500.
            throw new BusinessException(400, "WORKFLOW_PARAM_INVALID: definition 不符合 schema: "
                    + e.getClass().getSimpleName());
        }
    }

    private WorkflowDefinition parseDefinitionNode(String json) {
        try {
            return objectMapper.readValue(json, WorkflowDefinition.class);
        } catch (Exception e) {
            throw new BusinessException(500, "WORKFLOW_INTERNAL: 版本定义解析失败");
        }
    }

    private JsonNode readTree(String json) {
        if (json == null || json.isBlank()) {
            return objectMapper.createObjectNode();
        }
        try {
            return objectMapper.readTree(json);
        } catch (Exception e) {
            throw new BusinessException(500, "WORKFLOW_INTERNAL: 版本定义解析失败");
        }
    }

    /** Canonicalize output so the same definition has a stable SHA-256. Jackson uses declared field order. */
    private String writeDefinition(WorkflowDefinition definition) {
        try {
            return objectMapper.writeValueAsString(definition);
        } catch (Exception e) {
            throw new BusinessException(500, "WORKFLOW_INTERNAL: 定义序列化失败");
        }
    }

    private static String sha256Hex(String text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
