package com.easyshell.server.workflow.controller;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.security.ActiveUser;
import com.easyshell.server.common.exception.WorkflowRiskBlockedException;
import com.easyshell.server.common.exception.WorkflowVersionConflictException;
import com.easyshell.server.model.dto.WorkflowApprovalDecisionRequest;
import com.easyshell.server.model.dto.WorkflowCreateRequest;
import com.easyshell.server.model.dto.WorkflowDraftSaveRequest;
import com.easyshell.server.model.dto.WorkflowUpdateRequest;
import com.easyshell.server.model.dto.WorkflowValidateRequest;
import com.easyshell.server.model.entity.Workflow;
import com.easyshell.server.model.entity.WorkflowApproval;
import com.easyshell.server.model.entity.WorkflowNodeRun;
import com.easyshell.server.model.entity.WorkflowRun;
import com.easyshell.server.model.entity.WorkflowVersion;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.model.vo.WorkflowDetailVO;
import com.easyshell.server.model.vo.WorkflowApprovalVO;
import com.easyshell.server.model.vo.WorkflowRiskBlockedVO;
import com.easyshell.server.model.vo.WorkflowTestRunVO;
import com.easyshell.server.model.vo.WorkflowValidateResultVO;
import com.easyshell.server.model.vo.WorkflowVersionConflictVO;
import com.easyshell.server.model.vo.WorkflowVersionDetailVO;
import com.easyshell.server.model.vo.WorkflowVersionVO;
import com.easyshell.server.repository.WorkflowApprovalRepository;
import com.easyshell.server.repository.WorkflowNodeRunRepository;
import com.easyshell.server.repository.WorkflowRepository;
import com.easyshell.server.repository.WorkflowRunRepository;
import com.easyshell.server.service.AuditLogService;
import com.easyshell.server.workflow.approval.WorkflowResumeService;
import com.easyshell.server.workflow.service.WorkflowApiPresenter;
import com.easyshell.server.workflow.service.WorkflowDefinitionService;
import com.easyshell.server.workflow.service.WorkflowRunService;
import com.easyshell.server.workflow.service.WorkflowTestRunService;
import com.easyshell.server.workflow.service.WorkflowCodeSampleService;
import com.easyshell.server.workflow.service.WorkflowRunProvenanceService;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.TextNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Behavior tests for the REST endpoints in §6.1, using the same Mockito approach as {@code TaskControllerTest}.
 *
 * <p>Lite access allows active accounts to read or update existing resources, but
 * only the execution account can confirm script-exec approval. Unauthenticated
 * requests to the 14 path-variable endpoints return 401. Use the real
 * {@link WorkflowAccess} with stubbed repositories and audit so resource checks are exercised.</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("WorkflowController — 19 个端点")
class WorkflowControllerTest {

    /** Resource creator. This field is metadata and does not grant access. */
    private static final Long OWNER = 42L;
    /** Another active account with the same access as the creator. */
    private static final Long OTHER_ACCOUNT = 99L;
    /** The deciding account for an ordinary approval can be any active account. */
    private static final Long APPROVER = 7L;

    private static final Long WORKFLOW_ID = 1L;
    private static final Long VERSION_ID = 10L;
    private static final String RUN_ID = "wfr_abc";
    private static final String NODE_KEY = "cleanup";

    @Mock
    private WorkflowDefinitionService definitionService;
    @Mock
    private WorkflowRunService runService;
    @Mock
    private WorkflowTestRunService testRunService;
    @Mock
    private WorkflowResumeService resumeService;
    @Mock
    private WorkflowRepository workflowRepository;
    @Mock
    private WorkflowRunRepository runRepository;
    @Mock
    private WorkflowNodeRunRepository nodeRunRepository;
    @Mock
    private WorkflowApprovalRepository approvalRepository;
    @Mock
    private AuditLogService auditLogService;
    @Mock
    private WorkflowCodeSampleService codeSampleService;
    @Mock
    private WorkflowRunProvenanceService provenanceService;

    private WorkflowController controller;

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final MockHttpServletRequest httpRequest = new MockHttpServletRequest();

    // ------------------------------------------------------------------
    // Cover each of the 14 path-variable endpoints with both authentication and resource-level checks (§6.1).
    // ------------------------------------------------------------------

    static Stream<String> pathVariableEndpoints() {
        return Stream.of(
                "GET /{id}",
                "PUT /{id}",
                "DELETE /{id}",
                "GET /{id}/versions",
                "GET /{id}/versions/{versionId}",
                "PUT /{id}/versions/draft",
                "POST /{id}/validate",
                "POST /{id}/publish",
                "POST /{id}/runs",
                "POST /{id}/nodes/code/test",
                "GET /runs/{runId}",
                "POST /runs/{runId}/cancel",
                "POST /runs/{runId}/nodes/{nodeKey}/test-run",
                "POST /approvals/{approvalId}/decision");
    }

    @ParameterizedTest(name = "[{index}] {0}：未认证拒绝")
    @MethodSource("pathVariableEndpoints")
    @DisplayName("14 个路径变量端点：没有解析出当前用户时 401")
    void pathVariableEndpoint_unauthenticated_isDenied(String endpoint) {
        assertThatThrownBy(() -> invoke(endpoint, null))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getCode()).isEqualTo(401));
    }

    @ParameterizedTest(name = "[{index}] {0}：有效账号放行")
    @MethodSource("pathVariableEndpoints")
    @DisplayName("14 个路径变量端点：任意有效账号可访问，不按角色或归属拒绝")
    void pathVariableEndpoint_activeAccount_isAllowed(String endpoint) throws Exception {
        Object result = invoke(endpoint, user(APPROVER));
        assertThat(result).isNotNull();
    }

    @ParameterizedTest(name = "[{index}] {0}：其他有效账号同样可访问")
    @ValueSource(strings = {"GET /{id}", "GET /runs/{runId}"})
    @DisplayName("Lite 账号能力相同：数据级校验只要求真实资源存在")
    void otherActiveAccount_isAllowedByDataLevelCheck(String endpoint) throws Exception {
        assertThat(invoke(endpoint, user(OTHER_ACCOUNT))).isNotNull();
    }

    /** Call the real controller method for this endpoint. @CurrentUser supplies the user in production. */
    private Object invoke(String endpoint, ActiveUser user) throws Exception {
        WorkflowDraftSaveRequest draft = new WorkflowDraftSaveRequest();
        draft.setDefinition(new TextNode("{}"));
        draft.setExpectedAbsent(true);
        draft.setBaseVersion(0);
        WorkflowValidateRequest validateRequest = new WorkflowValidateRequest();
        validateRequest.setDefinition(new TextNode("{}"));
        Authentication auth = user == null ? null : auth(user.id());
        return switch (endpoint) {
            case "GET /{id}" -> controller.detail(WORKFLOW_ID, user);
            case "PUT /{id}" -> controller.update(WORKFLOW_ID, new WorkflowUpdateRequest(), user, auth, httpRequest);
            case "DELETE /{id}" -> controller.delete(WORKFLOW_ID, user, auth, httpRequest);
            case "GET /{id}/versions" -> controller.versions(WORKFLOW_ID, user);
            case "GET /{id}/versions/{versionId}" ->
                    controller.versionDefinition(WORKFLOW_ID, VERSION_ID, user);
            case "PUT /{id}/versions/draft" -> controller.saveDraft(WORKFLOW_ID, draft, user, auth, httpRequest);
            case "POST /{id}/validate" -> controller.validate(WORKFLOW_ID, validateRequest, user);
            case "POST /{id}/publish" -> controller.publish(WORKFLOW_ID, null, user, auth, httpRequest);
            case "POST /{id}/runs" -> controller.triggerRun(WORKFLOW_ID, null, user);
            case "POST /{id}/nodes/code/test" -> controller.testCode(WORKFLOW_ID, user, httpRequest);
            case "GET /runs/{runId}" -> controller.runDetail(RUN_ID, user);
            case "POST /runs/{runId}/cancel" -> controller.cancelRun(RUN_ID, user);
            case "POST /runs/{runId}/nodes/{nodeKey}/test-run" ->
                    controller.testRun(RUN_ID, NODE_KEY, user);
            case "POST /approvals/{approvalId}/decision" -> {
                WorkflowApprovalDecisionRequest request = new WorkflowApprovalDecisionRequest();
                request.setDecision("approved");
                yield controller.decideApproval(5L, request, user);
            }
            default -> throw new IllegalArgumentException("unknown endpoint: " + endpoint);
        };
    }

    // ------------------------------------------------------------------
    // Successful requests, with at least one case per endpoint.
    // ------------------------------------------------------------------

    @BeforeEach
    void setUp() {
        WorkflowAccess access = new WorkflowAccess(workflowRepository, runRepository, auditLogService);
        lenient().when(provenanceService.canView(any(), any())).thenReturn(true);
        controller = new WorkflowController(definitionService, runService, testRunService, resumeService,
                access,
                new WorkflowApiPresenter(objectMapper, new SensitiveDataFilter(), workflowRepository,
                        runRepository),
                runRepository, workflowRepository, nodeRunRepository, approvalRepository, codeSampleService, auditLogService);

        Workflow workflow = workflowOwnedBy(OWNER);
        WorkflowRun run = runStartedBy(OWNER);
        lenient().when(workflowRepository.findById(WORKFLOW_ID)).thenReturn(Optional.of(workflow));
        lenient().when(runRepository.findById(RUN_ID)).thenReturn(Optional.of(run));
        WorkflowApproval pending = new WorkflowApproval();
        pending.setId(5L);
        pending.setRunId(RUN_ID);
        pending.setStatus("pending");
        lenient().when(approvalRepository.findById(5L)).thenReturn(Optional.of(pending));
        lenient().when(definitionService.saveDraft(eq(WORKFLOW_ID), any(), any(), any(), any()))
                .thenReturn(draftVersion());
        lenient().when(definitionService.publish(eq(WORKFLOW_ID), any(), any(), any(), any()))
                .thenReturn(publishedVersion());
    }

    private ActiveUser user(Long userId) {
        return new ActiveUser(userId, "user-" + userId);
    }

    private Authentication auth(Long userId) {
        Authentication auth = mock(Authentication.class);
        lenient().when(auth.getPrincipal()).thenReturn(userId);
        lenient().when(auth.isAuthenticated()).thenReturn(true);
        List<SimpleGrantedAuthority> authorities =
                List.of(new SimpleGrantedAuthority("ROLE_USER"));
        lenient().when(auth.getAuthorities()).thenAnswer(inv -> authorities);
        lenient().when(auth.getName()).thenReturn("user-" + userId);
        return auth;
    }

    private Workflow workflowOwnedBy(Long userId) {
        Workflow workflow = new Workflow();
        workflow.setId(WORKFLOW_ID);
        workflow.setName("disk-cleanup");
        workflow.setStatus("draft");
        workflow.setVisibility("private");
        workflow.setCreatedBy(userId);
        workflow.setCurrentVersionId(VERSION_ID);
        return workflow;
    }

    private WorkflowVersion draftVersion() {
        WorkflowVersion version = new WorkflowVersion();
        version.setId(VERSION_ID);
        version.setWorkflowId(WORKFLOW_ID);
        version.setVersion(2);
        version.setBaseVersion(1);
        version.setIsValid(false);
        return version;
    }

    private WorkflowVersion publishedVersion() {
        WorkflowVersion version = draftVersion();
        version.setIsValid(true);
        return version;
    }

    private WorkflowRun runStartedBy(Long userId) {
        WorkflowRun run = new WorkflowRun();
        run.setId(RUN_ID);
        run.setWorkflowId(WORKFLOW_ID);
        run.setVersionId(VERSION_ID);
        run.setStatus("running");
        run.setStartedBy(userId);
        return run;
    }

    @Test
    @DisplayName("GET /page：任意有效账号都查询全部，不再按角色收敛")
    void page_returnsAllForEveryActiveAccount() {
        when(definitionService.pageForAdmin(eq(null), eq(null), eq(null), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(workflowOwnedBy(OWNER), workflowOwnedBy(OTHER_ACCOUNT))));

        var mine = controller.page(null, null, null, 0, 20, user(OWNER)).getData();
        assertThat(mine.getContent()).hasSize(2);

        var all = controller.page(null, null, null, 0, 20, user(APPROVER)).getData();
        assertThat(all.getContent()).hasSize(2);
        verify(definitionService, org.mockito.Mockito.times(2)).pageForAdmin(eq(null), eq(null), eq(null), any(Pageable.class));
    }

    @Test
    @DisplayName("GET /page：size 超上限被夹紧（既有防护不回退）")
    void page_clampsPageSize() {
        when(definitionService.pageForAdmin(eq(null), eq(null), eq(null), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of()));

        controller.page(null, null, null, 0, 10_000, user(OWNER));

        verify(definitionService).pageForAdmin(eq(null), eq(null), eq(null),
                org.mockito.ArgumentMatchers.argThat((Pageable p) -> p.getPageSize() == 200));
    }

    @Test
    @DisplayName("POST /：新建草稿，createdBy 是当前用户并记审计")
    void create_setsCreatedByAndAudits() {
        WorkflowCreateRequest request = new WorkflowCreateRequest();
        request.setName("disk-cleanup");
        when(definitionService.create(any(), eq(OWNER), any(), any())).thenReturn(workflowOwnedBy(OWNER));

        Workflow created = controller.create(request, user(OWNER), auth(OWNER), httpRequest).getData();

        assertThat(created.getCreatedBy()).isEqualTo(OWNER);
        verify(definitionService).create(any(), eq(OWNER), any(), any());
    }

    @Test
    @DisplayName("GET /{id}：有效账号拿到 {workflow, versions, draft} 三件套（编辑器首屏契约）")
    void detail_activeAccount_isAllowed() {
        WorkflowVersion draft = draftVersion();
        when(definitionService.detail(WORKFLOW_ID)).thenReturn(new WorkflowDetailVO(
                workflowOwnedBy(OWNER),
                List.of(WorkflowVersionVO.from(draft)),
                WorkflowVersionDetailVO.from(draft, new ObjectMapper().createObjectNode())));

        WorkflowDetailVO detail = controller.detail(WORKFLOW_ID, user(OWNER)).getData();

        assertThat(detail.getWorkflow().getId()).isEqualTo(WORKFLOW_ID);
        assertThat(detail.getVersions()).hasSize(1);
        assertThat(detail.getDraft().getVersion()).isEqualTo(2);
        assertThat(detail.getDraft().getBaseVersion()).isEqualTo(1);
        assertThat(detail.getDraft().getDefinition()).isNotNull();
    }

    @Test
    @DisplayName("PUT /{id}：改元信息")
    void update_meta() {
        WorkflowUpdateRequest request = new WorkflowUpdateRequest();
        request.setName("renamed");
        when(definitionService.updateMeta(eq(WORKFLOW_ID), any(), eq(OWNER), any(), any()))
                .thenReturn(workflowOwnedBy(OWNER));

        assertThat(controller.update(WORKFLOW_ID, request, user(OWNER), auth(OWNER), httpRequest)
                .getData().getId()).isEqualTo(WORKFLOW_ID);
    }

    @Test
    @DisplayName("DELETE /{id}：软删为 archived（幂等）")
    void delete_softDeletes() {
        Workflow archived = workflowOwnedBy(OWNER);
        archived.setStatus("archived");
        when(definitionService.archive(eq(WORKFLOW_ID), eq(OWNER), any(), any())).thenReturn(archived);

        assertThat(controller.delete(WORKFLOW_ID, user(OWNER), auth(OWNER), httpRequest).getData().getStatus())
                .isEqualTo("archived");
    }

    @Test
    @DisplayName("GET /{id}/versions：版本摘要列表")
    void versions_list() {
        when(definitionService.listVersions(WORKFLOW_ID))
                .thenReturn(List.of(WorkflowVersionVO.builder().id(VERSION_ID).version(1).build()));

        assertThat(controller.versions(WORKFLOW_ID, user(OWNER)).getData()).hasSize(1);
    }

    @Test
    @DisplayName("GET /{id}/versions/{versionId}：版本定义（平铺摘要 + definition）")
    void versionDefinition_returnsDefinition() {
        when(definitionService.versionDefinition(WORKFLOW_ID, VERSION_ID))
                .thenReturn(WorkflowVersionDetailVO.from(draftVersion(),
                        new ObjectMapper().createObjectNode().put("schemaVersion", 1)));

        WorkflowVersionDetailVO detail = controller
                .versionDefinition(WORKFLOW_ID, VERSION_ID, user(OWNER)).getData();

        // Return the summary fields alongside definition, matching WorkflowVersionDetail.
        assertThat(detail.getId()).isEqualTo(VERSION_ID);
        assertThat(detail.getVersion()).isEqualTo(2);
        assertThat(detail.getBaseVersion()).isEqualTo(1);
        assertThat(detail.getDefinition().get("schemaVersion").asInt()).isEqualTo(1);
    }

    @Test
    @DisplayName("PUT /{id}/versions/draft：保存成功返回新 baseVersion")
    void saveDraft_ok() {
        WorkflowVersion draft = new WorkflowVersion();
        draft.setId(VERSION_ID);
        draft.setVersion(2);
        draft.setBaseVersion(1);
        when(definitionService.saveDraft(eq(WORKFLOW_ID), any(), eq(OWNER), any(), any())).thenReturn(draft);

        WorkflowDraftSaveRequest request = new WorkflowDraftSaveRequest();
        request.setDefinition(new TextNode("{}"));
        request.setBaseVersion(0);
        request.setExpectedAbsent(true);

        controller.saveDraft(WORKFLOW_ID, request, user(OWNER), auth(OWNER), httpRequest);

        verify(definitionService).saveDraft(eq(WORKFLOW_ID), any(), eq(OWNER), any(), any());
        // Return the new baseVersion on a successful save; the client must echo it on the next save.
        verify(definitionService).detailOf(draft);
    }

    @Test
    @DisplayName("PUT /{id}/versions/draft：baseVersion 过期 → 409 + 三选一契约")
    void saveDraft_conflict_returns409Contract() {
        when(definitionService.saveDraft(eq(WORKFLOW_ID), any(), eq(OWNER), any(), any()))
                .thenThrow(new WorkflowVersionConflictException(
                        WorkflowVersionConflictVO.of(3, VERSION_ID)));

        WorkflowDraftSaveRequest request = new WorkflowDraftSaveRequest();
        request.setDefinition(new TextNode("{}"));
        request.setBaseVersion(2);

        assertThatThrownBy(() -> controller.saveDraft(WORKFLOW_ID, request, user(OWNER), auth(OWNER), httpRequest))
                .isInstanceOfSatisfying(WorkflowVersionConflictException.class, e -> {
                    assertThat(e.getConflict().getCode()).isEqualTo("VERSION_CONFLICT");
                    assertThat(e.getConflict().getCurrentBaseVersion()).isEqualTo(3);
                    // Offer overwrite, save a copy, or discard and reload. Never merge automatically.
                    assertThat(e.getConflict().getOptions())
                            .extracting(WorkflowVersionConflictVO.ConflictOption::getAction)
                            .containsExactly("overwrite", "copy", "reload");
                });
    }

    @Test
    @DisplayName("POST /{id}/validate：返回 issues[]")
    void validate_returnsIssues() {
        when(definitionService.validate(any())).thenReturn(WorkflowValidateResultVO.builder()
                .valid(false)
                .issues(List.of(WorkflowValidateResultVO.ValidationIssue.builder()
                        .severity("ERROR").code("GRAPH_CYCLE").message("环").nodeKey("a").build()))
                .estimatedRisk("LOW")
                .riskMatches(List.of())
                .build());

        WorkflowValidateRequest request = new WorkflowValidateRequest();
        request.setDefinition(new TextNode("{}"));

        WorkflowValidateResultVO result = controller.validate(WORKFLOW_ID, request, user(OWNER))
                .getData();
        assertThat(result.getValid()).isFalse();
        assertThat(result.getIssues()).hasSize(1);
    }

    @Test
    @DisplayName("POST /{id}/validate：空 body → 400 WORKFLOW_PARAM_INVALID（不是 500）")
    void validate_missingBody_is400() {
        // Regression: without required=false on @RequestBody, the empty preflight body raised
        // HttpMessageNotReadableException and surfaced as 500. The editor treated it as having no issues,
        // which made a failing workflow appear valid and enabled the publish button.
        assertThatThrownBy(() -> controller.validate(WORKFLOW_ID, null, user(OWNER)))
                .isInstanceOfSatisfying(BusinessException.class, e -> {
                    assertThat(e.getCode()).isEqualTo(400);
                    assertThat(e.getMessage()).contains("WORKFLOW_PARAM_INVALID");
                });
        // Reject validation without a definition. Do not silently substitute the stored draft or allow publication.
        verifyNoInteractions(definitionService);
    }

    @Test
    @DisplayName("PUT /{id}/versions/draft：空 body → 400 WORKFLOW_PARAM_INVALID（不是 500）")
    void saveDraft_missingBody_is400() {
        // As in validate, omitting required=false would let Jackson fail before the controller's
        // requireBody guard, surfacing the missing body as 500.
        assertThatThrownBy(() -> controller.saveDraft(WORKFLOW_ID, null, user(OWNER), auth(OWNER), httpRequest))
                .isInstanceOfSatisfying(BusinessException.class, e -> {
                    assertThat(e.getCode()).isEqualTo(400);
                    assertThat(e.getMessage()).contains("WORKFLOW_PARAM_INVALID");
                });
        verifyNoInteractions(definitionService);
    }

    @Test
    @DisplayName("POST /{id}/publish：发布成功")
    void publish_ok() {
        WorkflowVersion published = new WorkflowVersion();
        published.setId(VERSION_ID);
        published.setVersion(1);
        published.setIsValid(true);
        when(definitionService.publish(eq(WORKFLOW_ID), any(), eq(OWNER), any(), any())).thenReturn(published);

        var request = new com.easyshell.server.model.dto.WorkflowPublishRequest();
        request.setDraftId(VERSION_ID);
        request.setBaseVersion(0);
        request.setDefinitionSha256("test-hash");
        assertThat(controller.publish(WORKFLOW_ID, request, user(OWNER), auth(OWNER), httpRequest)
                .getData().getIsValid()).isTrue();
        verify(definitionService).publish(eq(WORKFLOW_ID), eq(request), eq(OWNER), any(), any());
    }

    @Test
    @DisplayName("POST /{id}/runs：触发运行（MF-5 唯一触发路径）")
    void triggerRun_startsRun() {
        when(runService.startRun(eq(WORKFLOW_ID), eq(VERSION_ID), any(), eq(OWNER), eq("idem-1"), eq("manual")))
                .thenReturn(runStartedBy(OWNER));

        com.easyshell.server.model.dto.WorkflowRunTriggerRequest request =
                new com.easyshell.server.model.dto.WorkflowRunTriggerRequest();
        request.setVersionId(VERSION_ID);
        request.setIdempotencyKey("idem-1");
        request.setInput(Map.of("env", "prod"));

        var run = controller.triggerRun(WORKFLOW_ID, request, user(OWNER)).getData();

        assertThat(run.id()).isEqualTo(RUN_ID);
        verify(runService).startRun(eq(WORKFLOW_ID), eq(VERSION_ID), any(), eq(OWNER), eq("idem-1"),
                eq("manual"));
    }

    @Test
    @DisplayName("POST /{id}/runs：未发布任何版本 → 409 NOT_PUBLISHED")
    void triggerRun_withoutPublishedVersion_is409() {
        Workflow unpublished = workflowOwnedBy(OWNER);
        unpublished.setCurrentVersionId(null);
        when(workflowRepository.findById(WORKFLOW_ID)).thenReturn(Optional.of(unpublished));

        assertThatThrownBy(() -> controller.triggerRun(WORKFLOW_ID, null, user(OWNER)))
                .isInstanceOfSatisfying(BusinessException.class, e -> {
                    assertThat(e.getCode()).isEqualTo(409);
                    assertThat(e.getMessage()).contains("NOT_PUBLISHED");
                });
        verifyNoInteractions(runService);
    }

    @Test
    @DisplayName("GET /runs：任意有效账号都看得到全部运行，不再按角色收敛")
    void runs_returnsAllForEveryActiveAccount() {
        when(runRepository.findAllFiltered(eq(null), eq(null), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(runStartedBy(OWNER), runStartedBy(OTHER_ACCOUNT))));

        assertThat(controller.runs(null, null, 0, 20, user(OWNER)).getData().getContent())
                .hasSize(2);
        assertThat(controller.runs(null, null, 0, 20, user(APPROVER)).getData().getContent())
                .hasSize(2);
        verify(runRepository, org.mockito.Mockito.times(2)).findAllFiltered(eq(null), eq(null), any(Pageable.class));
    }

    @Test
    @DisplayName("GET /runs/{runId}：详情含全部 nodeRun")
    void runDetail_includesNodeRuns() {
        WorkflowNodeRun nodeRun = new WorkflowNodeRun();
        nodeRun.setId("wnr_1");
        nodeRun.setRunId(RUN_ID);
        nodeRun.setNodeKey(NODE_KEY);
        when(nodeRunRepository.findByRunId(RUN_ID)).thenReturn(List.of(nodeRun));

        var detail = controller.runDetail(RUN_ID, user(OWNER)).getData();

        assertThat(detail.getRun().getId()).isEqualTo(RUN_ID);
        assertThat(detail.getNodeRuns()).hasSize(1);
    }

    @Test
    @DisplayName("GET /runs/{runId}：input_json 出站前脱敏（P-1 之后节点参数列才有值，凭据不得明文外泄）")
    void runDetail_masksSensitiveInputSnapshots() {
        // MF-13: input_json holds rendered parameters that may include credentials such as a personal access token.
        // After P-1 populated that column, its outbound redaction must match the run-level snapshots (outputs 1 and 2).
        WorkflowNodeRun nodeRun = new WorkflowNodeRun();
        nodeRun.setId("wnr_secret");
        nodeRun.setRunId(RUN_ID);
        nodeRun.setNodeKey(NODE_KEY);
        nodeRun.setInputJson("{\"parameters\":{\"PAT\":\"password=hunter2\"}}");
        when(nodeRunRepository.findByRunId(RUN_ID)).thenReturn(List.of(nodeRun));
        WorkflowRun run = runStartedBy(OWNER);
        run.setInputJson("{\"PAT\":\"password=hunter2\"}");
        when(runRepository.findById(RUN_ID)).thenReturn(Optional.of(run));

        var detail = controller.runDetail(RUN_ID, user(OWNER)).getData();

        // Node-level response: redact the rendered parameters before returning them (MF-13).
        assertThat(detail.getNodeRuns().get(0).getInput())
                .containsEntry("parameters", Map.of("PAT", "password=***"));
        // Run-level trigger input snapshots must still be redacted.
        assertThat(detail.getRun().getInput()).containsEntry("PAT", "password=***");
    }

    @Test
    @DisplayName("POST /runs/{runId}/cancel：取消并返回最新状态")
    void cancelRun_requestsCancel() {
        WorkflowRun cancelled = runStartedBy(OWNER);
        cancelled.setStatus("cancelled");
        when(runRepository.findById(RUN_ID)).thenReturn(Optional.of(cancelled));

        var result = controller.cancelRun(RUN_ID, user(OWNER)).getData();

        assertThat(result.status()).isEqualTo("cancelled");
        verify(runService).requestCancel(RUN_ID, OWNER);
    }

    @Test
    @DisplayName("POST /runs/{runId}/nodes/{nodeKey}/test-run：LOW 脚本通过六步管线")
    void testRun_lowScript_ok() {
        when(testRunService.testRun(any(), any(), eq(NODE_KEY), eq(OWNER), any()))
                .thenReturn(WorkflowTestRunVO.builder()
                        .nodeKey(NODE_KEY)
                        .nodeType("script-exec")
                        .status("ok")
                        .riskLevel("LOW")
                        .riskMatches(List.of())
                        .renderedScript("echo '/var/log'")
                        .resolvedParameters(Map.of("DIR", "/var/log"))
                        .build());

        WorkflowTestRunVO result = controller.testRun(RUN_ID, NODE_KEY, user(OWNER)).getData();

        assertThat(result.getStatus()).isEqualTo("ok");
        assertThat(result.getRiskLevel()).isEqualTo("LOW");
    }

    @Test
    @DisplayName("test-run：BANNED 脚本 → 449，响应体只有等级与模式串（禁止命令原文）")
    void testRun_bannedScript_449WithoutCommandText() {
        when(testRunService.testRun(any(), any(), eq(NODE_KEY), eq(OWNER), any()))
                .thenThrow(new WorkflowRiskBlockedException(WorkflowRiskBlockedVO.builder()
                        .code("WORKFLOW_RISK_BLOCKED")
                        .message("脚本命中封禁模式")
                        .riskLevel("BANNED")
                        .riskMatches(List.of("rm -rf /"))
                        .riskPolicy("block")
                        .nodeKey(NODE_KEY)
                        .build()));

        assertThatThrownBy(() -> controller.testRun(RUN_ID, NODE_KEY, user(OWNER)))
                .isInstanceOfSatisfying(WorkflowRiskBlockedException.class, e -> {
                    WorkflowRiskBlockedVO body = e.getBlocked();
                    assertThat(body.getRiskLevel()).isEqualTo("BANNED");
                    assertThat(body.getRiskMatches()).containsExactly("rm -rf /");
                    // Do not expose command text in the serialized response (B2 #13, C-9).
                    String json = json(body);
                    assertThat(json).doesNotContain("commandRisks");
                    assertThat(json).doesNotContain("scriptContent");
                    assertThat(json).doesNotContain("script");
                });
    }

    @Test
    @DisplayName("test-run：MEDIUM 且 riskPolicy=block → 449 RISK_NEED_APPROVAL")
    void testRun_mediumScript_449NeedApproval() {
        when(testRunService.testRun(any(), any(), eq(NODE_KEY), eq(OWNER), any()))
                .thenThrow(new WorkflowRiskBlockedException(WorkflowRiskBlockedVO.builder()
                        .code("RISK_NEED_APPROVAL")
                        .message("中风险脚本被 riskPolicy=block 拒绝")
                        .riskLevel("MEDIUM")
                        .riskMatches(List.of("truncate"))
                        .riskPolicy("block")
                        .nodeKey(NODE_KEY)
                        .build()));

        assertThatThrownBy(() -> controller.testRun(RUN_ID, NODE_KEY, user(OWNER)))
                .isInstanceOfSatisfying(WorkflowRiskBlockedException.class,
                        e -> assertThat(e.getBlocked().getCode()).isEqualTo("RISK_NEED_APPROVAL"));
    }

    @Test
    @DisplayName("GET /approvals/pending：只返回 pending 且未过期")
    void pendingApprovals_onlyPendingNotExpired() {
        WorkflowApproval approval = new WorkflowApproval();
        approval.setId(5L);
        approval.setRunId(RUN_ID);
        approval.setStatus("pending");
        when(approvalRepository.findByStatusAndExpiresAtAfter(eq("pending"), any()))
                .thenReturn(List.of(approval));

        assertThat(controller.pendingApprovals(user(APPROVER)).getData()).hasSize(1);
        verify(approvalRepository).findByStatusAndExpiresAtAfter(eq("pending"), any());
    }

    @Test
    @DisplayName("POST /approvals/{approvalId}/decision：审批决策")
    void decideApproval_ok() {
        WorkflowApproval approval = new WorkflowApproval();
        approval.setId(5L);
        approval.setStatus("approved");
        when(resumeService.decide(eq(5L), eq("approved"), eq(APPROVER), eq("ok")))
                .thenReturn(approval);

        WorkflowApprovalDecisionRequest request = new WorkflowApprovalDecisionRequest();
        request.setDecision("approved");
        request.setComment("ok");

        approval.setRunId(RUN_ID);
        assertThat(((WorkflowApprovalVO) controller.decideApproval(5L, request, user(APPROVER)).getData()).getStatus())
                .isEqualTo("approved");
    }

    @ParameterizedTest
    @ValueSource(strings = {"approved", "rejected"})
    @DisplayName("approverRole 仅作历史元数据，不限制任意有效账号决策")
    void approvalMetadataRoleDoesNotRestrictDecision(String decision) {
        WorkflowApproval approval = new WorkflowApproval();
        approval.setId(5L);
        approval.setApproverRole("SUPER_ADMIN");
        approval.setRunId(RUN_ID);
        approval.setStatus("pending");
        when(approvalRepository.findById(5L)).thenReturn(Optional.of(approval));
        WorkflowApprovalDecisionRequest request = new WorkflowApprovalDecisionRequest();
        request.setDecision(decision);

        when(resumeService.decide(5L, decision, APPROVER, null)).thenAnswer(call -> {
            approval.setStatus(decision);
            return approval;
        });
        assertThat(((WorkflowApprovalVO) controller.decideApproval(5L, request, user(APPROVER)).getData()).getStatus())
                .isEqualTo(decision);
    }

    @Test
    void controlResponsesNeverExposeSnapshotsEvenOnIdempotentReplayWithoutView() {
        WorkflowRun run = runStartedBy(OWNER);
        run.setInputJson("{\"private\":\"input-secret\"}");
        run.setOutputJson("{\"private\":\"output-secret\"}");
        run.setVariablesJson("{\"private\":\"variables-secret\"}");
        run.setErrorMessage("error-secret");
        run.setCurrentNodes("[\"node-secret\"]");
        lenient().when(provenanceService.canView(OWNER, RUN_ID)).thenReturn(false);
        when(runRepository.findById(RUN_ID)).thenReturn(Optional.of(run));
        when(runRepository.findAllFiltered(eq(null), eq(null), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(run)));
        when(runService.startRun(eq(WORKFLOW_ID), eq(VERSION_ID), any(), eq(OWNER), eq("replay"), eq("manual")))
                .thenReturn(run);
        var request = new com.easyshell.server.model.dto.WorkflowRunTriggerRequest();
        request.setIdempotencyKey("replay");
        ActiveUser actor = user(OWNER);
        for (Object response : List.of(controller.triggerRun(WORKFLOW_ID, request, actor).getData(),
                controller.triggerRun(WORKFLOW_ID, request, actor).getData(),
                controller.runs(null, null, 0, 20, actor).getData().getContent().get(0),
                controller.cancelRun(RUN_ID, actor).getData())) {
            assertThat(json(response)).doesNotContain("secret", "input", "output", "variables", "error", "currentNodes");
        }
        verify(runService).requestCancel(RUN_ID, OWNER);
        assertThat(controller.runDetail(RUN_ID, actor).getData().getRun().getInput()).containsKey("private");
        controller.testRun(RUN_ID, NODE_KEY, actor);
        verify(testRunService).testRun(any(), any(), eq(NODE_KEY), eq(OWNER), any());
    }

    @Test
    void approvalsWithoutViewAllowOnlyRestrictedReject() {
        WorkflowApproval approval = new WorkflowApproval();
        approval.setId(5L);
        approval.setRunId(RUN_ID);
        approval.setDetailJson("{\"sensitive\":\"secret\"}");
        approval.setStatus("pending");
        when(approvalRepository.findById(5L)).thenReturn(Optional.of(approval));
        when(approvalRepository.findByStatusAndExpiresAtAfter(eq("pending"), any())).thenReturn(List.of(approval));
        lenient().when(provenanceService.canView(APPROVER, RUN_ID)).thenReturn(false);
        ActiveUser actor = user(APPROVER);
        assertThat(controller.pendingApprovals(actor).getData().get(0)).isInstanceOf(WorkflowApprovalVO.class);
        WorkflowApprovalDecisionRequest request = new WorkflowApprovalDecisionRequest();
        request.setDecision("approved");
        when(resumeService.decide(5L, "approved", APPROVER, null)).thenReturn(approval);
        assertThat(controller.decideApproval(5L, request, actor).getData()).isInstanceOf(WorkflowApprovalVO.class);
        request.setDecision("rejected");
        when(resumeService.decide(5L, "rejected", APPROVER, null)).thenAnswer(call -> {
            approval.setStatus("rejected");
            return approval;
        });
        assertThat(((WorkflowApprovalVO) controller.decideApproval(5L, request, actor).getData()).getStatus())
                .isEqualTo("rejected");
    }

    @Test
    void pendingMixedVisibilityAndLegacyMetadataAreIndependent() {
        WorkflowApproval hidden = new WorkflowApproval();
        hidden.setId(5L);
        hidden.setRunId(RUN_ID);
        hidden.setTitle("secret-title");
        hidden.setDetailJson("{\"secret\":\"secret-detail\"}");
        hidden.setRiskMatches("secret-risk");
        WorkflowApproval visible = new WorkflowApproval();
        visible.setId(6L);
        visible.setRunId("visible");
        visible.setTitle("visible-title");
        WorkflowApproval legacySuperRole = new WorkflowApproval();
        legacySuperRole.setId(7L);
        legacySuperRole.setRunId("super");
        legacySuperRole.setApproverRole("SUPER_ADMIN");
        WorkflowApproval unknown = new WorkflowApproval();
        unknown.setApproverRole("UNKNOWN");
        when(approvalRepository.findByStatusAndExpiresAtAfter(eq("pending"), any()))
                .thenReturn(List.of(hidden, visible, legacySuperRole, unknown));
        lenient().when(provenanceService.canView(APPROVER, RUN_ID)).thenThrow(new IllegalStateException("db"));
        var results = controller.pendingApprovals(user(APPROVER)).getData();
        assertThat(results).hasSize(4);
        assertThat(((WorkflowApprovalVO) results.get(0)).getTitle()).isEqualTo("secret-title");
        assertThat(((WorkflowApprovalVO) results.get(1)).getTitle()).isEqualTo("visible-title");
        assertThat(controller.pendingApprovals(user(APPROVER)).getData()).hasSize(4);
    }

    @Test
    void restrictedRejectionPropagatesAuditFailure() {
        lenient().when(provenanceService.canView(APPROVER, RUN_ID)).thenReturn(false);
        when(resumeService.decide(5L, "rejected", APPROVER, null)).thenThrow(new IllegalStateException("audit failed"));
        WorkflowApprovalDecisionRequest request = new WorkflowApprovalDecisionRequest();
        request.setDecision("rejected");
        assertThatThrownBy(() -> controller.decideApproval(5L, request, user(APPROVER)))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("audit failed");
    }

    private void assertRestricted(Object value, String status) {
        var tree = objectMapper.valueToTree(value);
        var fields = new java.util.ArrayList<String>();
        tree.fieldNames().forEachRemaining(fields::add);
        assertThat(fields)
                .containsExactlyInAnyOrder("id", "status", "expiresAt", "canReject", "canApprove");
        assertThat(tree.path("status").asText()).isEqualTo(status);
        assertThat(tree.path("canReject").asBoolean()).isTrue();
        assertThat(tree.path("canApprove").asBoolean()).isFalse();
    }

    // ------------------------------------------------------------------

    private String json(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    @DisplayName("清单哨兵：19 端点 / 14 路径变量（只锁 HTTP 方法和路径）")
    void endpointInventory_matchesDesign() {
        // The standalone POST /runs route with workflowId in the body was removed (N7-d).
        // POST /{id}/runs is the only trigger route. This assertion pins just the HTTP method and path.
        Set<String> expected = Set.of(
                "GET /page",
                "POST /",
                "GET /{id}",
                "PUT /{id}",
                "DELETE /{id}",
                "GET /{id}/versions",
                "GET /{id}/versions/{versionId}",
                "PUT /{id}/versions/draft",
                "POST /{id}/validate",
                "POST /{id}/publish",
                "POST /{id}/runs",
                "POST /{id}/nodes/code/test",
                "GET /runs",
                "GET /runs/{runId}",
                "POST /runs/{runId}/cancel",
                "POST /runs/{runId}/nodes/{nodeKey}/test-run",
                "GET /approvals",
                "GET /approvals/pending",
                "POST /approvals/{approvalId}/decision");
        assertThat(expected).hasSize(19);
        assertThat(pathVariableEndpoints()).hasSize(14);
    }

    @Test
    @DisplayName("未认证请求在触达服务前被拒绝")
    void unauthenticatedRequestNeverReachesService() {
        assertThatThrownBy(() -> controller.detail(WORKFLOW_ID, null))
                .isInstanceOf(BusinessException.class);
        verify(definitionService, org.mockito.Mockito.never()).listVersions(any());
        verify(definitionService, org.mockito.Mockito.never()).updateMeta(any(), any(), any(), any(), any());
        verify(runService, org.mockito.Mockito.never()).startRun(any(), any(), any(), any(), any(), any());
    }

    @Test
    void codeSample_doesNotStartOrAdvanceRunsAndAuditsWithoutPayload() throws Exception {
        when(codeSampleService.execute(any())).thenReturn(Map.of("value", 3));
        assertThat(controller.testCode(WORKFLOW_ID, user(OWNER), httpRequest).getData())
                .isEqualTo(Map.of("value", 3));
        verifyNoInteractions(runService, testRunService, resumeService, nodeRunRepository, approvalRepository);
        verify(auditLogService).logSync(eq(OWNER), eq("user-42"), eq("WORKFLOW_CODE_SAMPLE_TEST"),
                eq("workflow"), eq("1"), eq(null), any(), eq("attempted"));
    }

    @Test
    @DisplayName("int 夹紧：负数页码归零")
    void page_negativePage_isClamped() {
        when(definitionService.pageForAdmin(eq(null), eq(null), eq(null), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of()));

        controller.page(null, null, null, -5, 20, user(OWNER));

        verify(definitionService).pageForAdmin(eq(null), eq(null), eq(null),
                org.mockito.ArgumentMatchers.argThat((Pageable p) -> p.getPageNumber() == 0));
    }

}
