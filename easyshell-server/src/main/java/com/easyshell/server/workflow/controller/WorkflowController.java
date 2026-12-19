package com.easyshell.server.workflow.controller;

import com.easyshell.server.repository.WorkflowPages;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.common.result.R;
import com.easyshell.server.model.dto.WorkflowApprovalDecisionRequest;
import com.easyshell.server.model.dto.WorkflowCreateRequest;
import com.easyshell.server.model.dto.WorkflowDraftSaveRequest;
import com.easyshell.server.model.dto.WorkflowPublishRequest;
import com.easyshell.server.model.dto.WorkflowRunTriggerRequest;
import com.easyshell.server.model.dto.WorkflowUpdateRequest;
import com.easyshell.server.model.dto.WorkflowValidateRequest;
import com.easyshell.server.model.entity.Workflow;
import com.easyshell.server.model.entity.WorkflowApproval;
import com.easyshell.server.model.entity.WorkflowRun;
import com.easyshell.server.model.entity.WorkflowVersion;
import com.easyshell.server.model.vo.WorkflowDetailVO;
import com.easyshell.server.model.vo.WorkflowSummaryVO;
import com.easyshell.server.model.vo.WorkflowRunDetailVO;
import com.easyshell.server.model.vo.WorkflowTestRunVO;
import com.easyshell.server.model.vo.WorkflowValidateResultVO;
import com.easyshell.server.model.vo.WorkflowVersionDetailVO;
import com.easyshell.server.model.vo.WorkflowVersionVO;
import com.easyshell.server.repository.WorkflowApprovalRepository;
import com.easyshell.server.repository.WorkflowNodeRunRepository;
import com.easyshell.server.repository.WorkflowRunRepository;
import com.easyshell.server.repository.WorkflowRepository;
import com.easyshell.server.security.ActiveUser;
import com.easyshell.server.security.CurrentUser;
import com.easyshell.server.service.AuditLogService;
import com.easyshell.server.workflow.approval.WorkflowResumeService;
import com.easyshell.server.workflow.service.WorkflowApiPresenter;
import com.easyshell.server.workflow.service.WorkflowDefinitionService;
import com.easyshell.server.workflow.service.WorkflowRunService;
import com.easyshell.server.workflow.service.WorkflowTestRunService;
import com.easyshell.server.workflow.service.WorkflowCodeSampleService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDateTime;
import java.io.IOException;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Stream;

/**
 * REST API for the workflow engine (19 endpoints, including 14 with path variables).
 *
 * <p>Method-level annotations require authentication. {@link WorkflowAccess} then
 * checks for an active account and an existing resource; execution confirmation
 * also requires the current execution account. All 14 path-variable endpoints
 * use {@link WorkflowAccess} rather than duplicating those checks in the controller.</p>
 *
 * <p>The M1 design defers retry and custom triggers to M2, and replay, /draft,
 * /templates, and webhooks to M3. Single-node test-run implements option 3.
 * {@code POST /{id}/runs} is the only trigger endpoint and uses
 * {@code requireWorkflowOwner}; the standalone POST /runs was removed (N7-d).</p>
 *
 * <p>{@link WorkflowApiPresenter} owns response shaping, JSON decoding, redaction,
 * and omission of internal fields. {@code WorkflowApiContractTest} pins field
 * names and nesting across endpoints.</p>
 */
@Slf4j
@RestController
@RequestMapping("/api/v1/workflow")
public class WorkflowController {

    private static final int MAX_PAGE_SIZE = 200;
    private static final int APPROVAL_LOOKUP_BATCH = 500;

    private final WorkflowDefinitionService definitionService;
    private final WorkflowPages pages;
    private final WorkflowRunService runService;
    private final WorkflowTestRunService testRunService;
    private final WorkflowResumeService resumeService;
    private final WorkflowAccess access;
    private final WorkflowApiPresenter presenter;
    private final WorkflowRunRepository runRepository;
    private final WorkflowRepository workflowRepository;
    private final WorkflowNodeRunRepository nodeRunRepository;
    private final WorkflowApprovalRepository approvalRepository;
    private final WorkflowCodeSampleService codeSampleService;
    private final AuditLogService auditLogService;

    public WorkflowController(WorkflowDefinitionService definitionService,
                              WorkflowRunService runService,
                              WorkflowTestRunService testRunService,
                              WorkflowResumeService resumeService,
                              WorkflowAccess access,
                              WorkflowApiPresenter presenter,
                              WorkflowRunRepository runRepository,
                              WorkflowRepository workflowRepository,
                              WorkflowNodeRunRepository nodeRunRepository,
                              WorkflowApprovalRepository approvalRepository,
                              WorkflowCodeSampleService codeSampleService,
                              AuditLogService auditLogService, WorkflowPages pages) {
        this.pages = pages;
        this.definitionService = definitionService;
        this.runService = runService;
        this.testRunService = testRunService;
        this.resumeService = resumeService;
        this.access = access;
        this.presenter = presenter;
        this.runRepository = runRepository;
        this.workflowRepository = workflowRepository;
        this.nodeRunRepository = nodeRunRepository;
        this.approvalRepository = approvalRepository;
        this.codeSampleService = codeSampleService;
        this.auditLogService = auditLogService;
    }

    // ==================================================================
    // 1. GET /page: global listing for all active accounts.
    // ==================================================================

    @GetMapping("/page")
    public R<Page<WorkflowSummaryVO>> page(
            @RequestParam(required = false) String status,
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) String category,
            @RequestParam Map<String, String> params,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size,
            @CurrentUser ActiveUser user) {
        PageRequest pageable = PageRequest.of(Math.max(page, 0),
                Math.min(Math.max(size, 1), MAX_PAGE_SIZE));
        var results = pages.definitions(status, keyword, category, pageable, params);
        definitionService.fillCurrentVersions(results.getContent());
        return R.ok(presenter.workflowPage(results));
    }

    // ==================================================================
    // 2. POST /: create a draft.
    // ==================================================================

    @PostMapping
    @PreAuthorize("isAuthenticated()")
    public R<Workflow> create(@Valid @RequestBody WorkflowCreateRequest request, @CurrentUser ActiveUser user,
                              Authentication auth, HttpServletRequest httpRequest) {
        Workflow workflow = definitionService.create(request, user.id(), auth,
                httpRequest.getRemoteAddr());
        return R.ok(workflow);
    }

    // ==================================================================
    // 3–5. GET, PUT, and DELETE /{id}: details, metadata updates, and soft deletion.
    // ==================================================================

    @GetMapping("/{id}")
    public R<WorkflowDetailVO> detail(@PathVariable Long id, @CurrentUser ActiveUser user) {
        access.requireWorkflowOwner(id, user);
        return R.ok(definitionService.detail(id));
    }

    @PutMapping("/{id}")
    @PreAuthorize("isAuthenticated()")
    public R<Workflow> update(@PathVariable Long id, @Valid @RequestBody WorkflowUpdateRequest request,
                              @CurrentUser ActiveUser user, Authentication auth, HttpServletRequest httpRequest) {
        access.requireWorkflowOwner(id, user);
        Workflow workflow = definitionService.updateMeta(id, request, user.id(), auth,
                httpRequest.getRemoteAddr());
        return R.ok(workflow);
    }

    @DeleteMapping("/{id}")
    @PreAuthorize("isAuthenticated()")
    public R<Workflow> delete(@PathVariable Long id, @CurrentUser ActiveUser user, Authentication auth,
                              HttpServletRequest httpRequest) {
        access.requireWorkflowOwner(id, user);
        Workflow workflow = definitionService.archive(id, user.id(), auth,
                httpRequest.getRemoteAddr());
        return R.ok(workflow);
    }

    // ==================================================================
    // 6–8. List versions, read a version definition, and save a draft (HTTP 409 on optimistic-lock conflict).
    // ==================================================================

    @GetMapping("/{id}/versions")
    public R<List<WorkflowVersionVO>> versions(@PathVariable Long id, @CurrentUser ActiveUser user) {
        access.requireWorkflowOwner(id, user);
        return R.ok(definitionService.listVersions(id));
    }

    @GetMapping("/{id}/versions/{versionId}")
    public R<WorkflowVersionDetailVO> versionDefinition(@PathVariable Long id, @PathVariable Long versionId,
                                                        @CurrentUser ActiveUser user) {
        access.requireWorkflowOwner(id, user);
        return R.ok(definitionService.versionDefinition(id, versionId));
    }

    @PutMapping("/{id}/versions/draft")
    @PreAuthorize("isAuthenticated()")
    public R<WorkflowVersionDetailVO> saveDraft(@PathVariable Long id,
                                                @RequestBody(required = false) WorkflowDraftSaveRequest request,
                                                @CurrentUser ActiveUser user, Authentication auth,
                                                HttpServletRequest httpRequest) {
        access.requireWorkflowOwner(id, user);
        // As with validation, let this guard return 400 WORKFLOW_PARAM_INVALID for a missing body.
        // Otherwise Jackson can raise HttpMessageNotReadableException before the guard is reached.
        requireBody(request);
        WorkflowVersion draft = definitionService.saveDraft(id, request, user.id(), auth,
                httpRequest.getRemoteAddr());
        // Return the saved definition with the new baseVersion token.
        // The client needs the token for its next save and the definition to verify what was stored (§4.6).
        return R.ok(definitionService.detailOf(draft));
    }

    // ==================================================================
    // 9–11. Validate, publish, and trigger a run.
    // ==================================================================

    @PostMapping("/{id}/validate")
    @PreAuthorize("isAuthenticated()")
    public R<WorkflowValidateResultVO> validate(@PathVariable Long id,
                                                @RequestBody(required = false) WorkflowValidateRequest request,
                                                @CurrentUser ActiveUser user) {
        access.requireWorkflowOwner(id, user);
        // A missing body must return 400 WORKFLOW_PARAM_INVALID rather than a Jackson error surfaced as 500.
        // Previously, required=false was missing, so an empty validation request failed before the access check.
        // The client treated the 500 as having no issues and showed failing workflows as valid.
        // Publish still returned 422, but the preflight check had incorrectly enabled the publish button.
        requireBody(request);
        return R.ok(definitionService.validate(request.getDefinition()));
    }

    @PostMapping("/{id}/publish")
    @PreAuthorize("isAuthenticated()")
    public R<WorkflowVersionVO> publish(@PathVariable Long id,
                                        @RequestBody(required = false) WorkflowPublishRequest request,
                                        @CurrentUser ActiveUser user, Authentication auth,
                                        HttpServletRequest httpRequest) {
        access.requireWorkflowOwner(id, user);
        WorkflowVersion version = definitionService.publish(id,
                request, user.id(), auth,
                httpRequest.getRemoteAddr());
        return R.ok(WorkflowVersionVO.from(version));
    }

    @PostMapping(value = "/{id}/nodes/code/test", consumes = "application/json")
    @PreAuthorize("isAuthenticated()")
    public R<Object> testCode(@PathVariable Long id, @CurrentUser ActiveUser user,
                              HttpServletRequest request) throws IOException {
        access.requireWorkflowOwner(id, user);
        auditLogService.logSync(user.id(), user.username(), "WORKFLOW_CODE_SAMPLE_TEST",
                "workflow", id.toString(), null, request.getRemoteAddr(), "attempted");
        return R.ok(codeSampleService.execute(request.getInputStream()));
    }

    @PostMapping("/{id}/runs")
    @PreAuthorize("isAuthenticated()")
    public R<WorkflowApiPresenter.RunControlSummary> triggerRun(@PathVariable Long id,
                                     @RequestBody(required = false) WorkflowRunTriggerRequest request,
                                     @CurrentUser ActiveUser user) {
        Workflow workflow = access.requireWorkflowOwner(id, user);
        WorkflowRunTriggerRequest body = request == null ? new WorkflowRunTriggerRequest() : request;
        Long versionId = body.getVersionId() != null ? body.getVersionId() : workflow.getCurrentVersionId();
        if (versionId == null) {
            throw new BusinessException(409, "NOT_PUBLISHED: 尚未发布任何版本，请先发布");
        }
        WorkflowRun run = runService.startRun(id, versionId, body.getInput(), user.id(),
                body.getIdempotencyKey(), "manual");
        return R.ok(presenter.runControlSummary(run));
    }

    // ==================================================================
    // 12–14. List, inspect, and cancel runs.
    // ==================================================================

    @GetMapping("/runs")
    public R<Page<WorkflowApiPresenter.RunControlSummary>> runs(
            @RequestParam Map<String, String> params,
            @RequestParam(required = false) Long workflowId,
            @RequestParam(required = false) String status,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size,
            @CurrentUser ActiveUser user) {
        PageRequest pageable = PageRequest.of(Math.max(page, 0),
                Math.min(Math.max(size, 1), MAX_PAGE_SIZE));
        String statusFilter = blankToNull(status);
        Page<WorkflowRun> runs = pages.runs(statusFilter, workflowId, pageable, params);
        return R.ok(runs.map(presenter::runControlSummary));
    }

    @GetMapping("/runs/{runId}")
    public R<WorkflowRunDetailVO> runDetail(@PathVariable String runId, @CurrentUser ActiveUser user) {
        WorkflowRun run = access.requireRunAccess(runId, user);
        return R.ok(presenter.runDetail(run, nodeRunRepository.findByRunId(runId)));
    }

    @PostMapping("/runs/{runId}/cancel")
    @PreAuthorize("isAuthenticated()")
    public R<WorkflowApiPresenter.RunControlSummary> cancelRun(@PathVariable String runId,
                                                               @CurrentUser ActiveUser user) {
        WorkflowRun run = access.requireRunControl(runId, user);
        runService.requestCancel(runId, user.id());
        return R.ok(presenter.runControlSummary(runRepository.findById(runId).orElse(run)));
    }

    // ==================================================================
    // 15. POST /runs/{runId}/nodes/{nodeKey}/test-run: preview a single node.
    // ==================================================================

    @PostMapping("/runs/{runId}/nodes/{nodeKey}/test-run")
    @PreAuthorize("isAuthenticated()")
    public R<WorkflowTestRunVO> testRun(@PathVariable String runId, @PathVariable String nodeKey,
                                        @CurrentUser ActiveUser user) {
        WorkflowRun run = access.requireRunAccess(runId, user);
        // A test run can show a rendered script. This read requires an active account and an existing run/workflow.
        // Final execution confirmation for script-exec also requires the current execution account.
        Workflow workflow = access.requireWorkflowOwner(run.getWorkflowId(), user);
        WorkflowTestRunVO result = testRunService.testRun(run, workflow, nodeKey,
                user.id(), user.username());
        return R.ok(result);
    }

    // ==================================================================
    // 16–17. List pending approvals and record a decision.
    // ==================================================================

    @GetMapping("/approvals/pending")
    @PreAuthorize("isAuthenticated()")
    public R<List<Object>> pendingApprovals(@CurrentUser ActiveUser user) {
        access.requireApprovalAdmin(user);
        // Return only unexpired pending approvals. WorkflowWatchdog marks expired approvals as timeout.
        List<WorkflowApproval> approvals = approvalRepository.findByStatusAndExpiresAtAfter("pending", LocalDateTime.now());
        return R.ok(approvalResponses(approvals, user));
    }

    @GetMapping("/approvals")
    @PreAuthorize("isAuthenticated()")
    public R<List<Object>> approvalHistory(
            @RequestParam(defaultValue = "all") String status, @CurrentUser ActiveUser user) {
        access.requireApprovalAdmin(user);
        var normalized = status == null ? "all" : status;
        var approvals = "all".equals(normalized)
                ? approvalRepository.findTop100ByOrderByCreatedAtDesc()
                : approvalRepository.findTop100ByStatusOrderByCreatedAtDesc(normalized);
        return R.ok(approvalResponses(approvals, user));
    }

    private List<Object> approvalResponses(List<WorkflowApproval> approvals, ActiveUser user) {
        record Item(WorkflowApproval approval, boolean visible) {}
        var items = approvals.stream().map(a -> new Item(a, access.canViewApproval(user, a))).toList();
        var runs = lookup(items.stream().filter(Item::visible).map(item -> item.approval().getRunId()),
                runRepository::findAllById, WorkflowRun::getId);
        var workflows = lookup(runs.rows().values().stream().map(WorkflowRun::getWorkflowId),
                workflowRepository::findAllById, Workflow::getId);
        return items.stream().map(item -> {
            var approval = item.approval();
            var run = runs.rows().get(approval.getRunId());
            boolean available = item.visible() && !runs.failed().contains(approval.getRunId())
                    && (run == null || !workflows.failed().contains(run.getWorkflowId()));
            return approvalResponse(approval, available, user, runs.rows(), workflows.rows());
        }).toList();
    }

    private record Lookup<K, V>(Map<K, V> rows, Set<K> failed) {}

    // Missing references retain nullable display fields. Failed reads require the restricted summary.
    private static <K, V> Lookup<K, V> lookup(Stream<K> keys, Function<List<K>, List<V>> fetch, Function<V, K> id) {
        var ids = keys.filter(Objects::nonNull).distinct().toList();
        var rows = new LinkedHashMap<K, V>();
        var failed = new HashSet<K>();
        for (int start = 0; start < ids.size(); start += APPROVAL_LOOKUP_BATCH) {
            var batch = ids.subList(start, Math.min(start + APPROVAL_LOOKUP_BATCH, ids.size()));
            try {
                for (var row : fetch.apply(batch)) rows.put(id.apply(row), row);
            } catch (RuntimeException unavailable) {
                failed.addAll(batch);
                log.warn("Unable to load approval references; restricting affected summaries");
            }
        }
        return new Lookup<>(rows, failed);
    }

    @PostMapping("/approvals/{approvalId}/decision")
    @PreAuthorize("isAuthenticated()")
    public R<Object> decideApproval(@PathVariable Long approvalId,
                                              @Valid @RequestBody WorkflowApprovalDecisionRequest request,
                                              @CurrentUser ActiveUser user) {
        access.requireApprovalAdmin(user);
        requireBody(request);
        WorkflowApproval existing = approvalRepository.findById(approvalId)
                .orElseThrow(() -> new BusinessException(404, "APPROVAL_NOT_FOUND"));
        access.requireApprovalAdmin(user, existing);
        if (!"pending".equals(existing.getStatus())) {
            throw new BusinessException(409, "APPROVAL_DECIDED");
        }
        boolean viewBeforeDecision = access.canViewApproval(user, existing);
        if (!"rejected".equals(request.getDecision())) {
            access.requireApprovalContentAccess(user, existing);
        }
        WorkflowApproval approval = resumeService.decide(approvalId, request.getDecision(),
                user.id(), request.getComment());
        if (approval == null) return R.ok(null);
        return R.ok(approvalResponse(approval, viewBeforeDecision && access.canViewApproval(user, approval), user));
    }

    private Object approvalResponse(WorkflowApproval approval, boolean canView, ActiveUser user) {
        return approvalResponse(approval, canView, user, null, null);
    }

    private Object approvalResponse(WorkflowApproval approval, boolean canView, ActiveUser user,
                                    Map<String, WorkflowRun> runsById,
                                    Map<Long, Workflow> workflowsById) {
        if (canView) {
            try {
                return presenter.approval(approval, access.approvalCapabilities(user, approval, runsById),
                        runsById, workflowsById);
            } catch (Exception e) {
                log.warn("Unable to assemble approval detail; returning restricted summary");
            }
        }
        return presenter.restrictedApproval(approval);
    }

    // ------------------------------------------------------------------

    /** Respond with 400 for a missing request body rather than surfacing a Jackson failure as 500. */
    private static void requireBody(Object body) {
        if (body == null) {
            throw new BusinessException(400, "WORKFLOW_PARAM_INVALID: 请求体不能为空");
        }
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }
}
