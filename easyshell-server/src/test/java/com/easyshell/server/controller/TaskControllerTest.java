package com.easyshell.server.controller;

import com.easyshell.server.common.query.ListQuery;

import com.easyshell.server.ai.config.AgenticConfigService;
import com.easyshell.server.ai.model.vo.CommandRisk;
import com.easyshell.server.ai.model.vo.RiskAssessment;
import com.easyshell.server.ai.risk.CommandRiskEngine;
import com.easyshell.server.ai.risk.RiskLevel;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.security.ActiveUser;
import com.easyshell.server.security.CurrentUserArgumentResolver;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.service.TaskPreparation;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.common.exception.GlobalExceptionHandler;
import com.easyshell.server.model.dto.TaskCreateRequest;
import com.easyshell.server.model.entity.Task;
import com.easyshell.server.model.entity.Job;
import com.easyshell.server.model.entity.WorkflowNodeRun;
import com.easyshell.server.model.vo.TaskDetailVO;
import com.easyshell.server.repository.WorkflowNodeRunRepository;
import com.easyshell.server.service.AuditLogService;
import com.easyshell.server.service.TaskService;
import com.easyshell.server.common.result.R;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.Page;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * TaskController Lite access: all active accounts can read executions, including history
 * across changes to execution identity or host generation. Writes still pass through
 * the single dispatch risk gate.
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("TaskController — 任务读写端点的 Lite 访问语义")
class TaskControllerTest {

    private static final String SECRET = "PRIVATE_COMMAND_SENTINEL_8675309";
    private final ObjectMapper mapper = new ObjectMapper();

    @Mock
    private TaskService taskService;
    @Mock
    private AuditLogService auditLogService;
    @Mock private WorkflowNodeRunRepository nodeRunRepository;
    @Mock private com.easyshell.server.repository.TaskAccessQueryRepository taskAccessQueries;
    @Mock private LiteUserAccess liteUsers;

    private TaskController controller;

    private ActiveUser user(Long userId) {
        return new ActiveUser(userId, "user-" + userId);
    }

    private User activeUser(Long userId) {
        User user = new User();
        user.setId(userId);
        user.setUsername("user-" + userId);
        user.setStatus(1);
        return user;
    }

    private Authentication auth(Long userId) {
        return UsernamePasswordAuthenticationToken.authenticated(userId, null, List.of());
    }

    @BeforeEach
    void setUp() {
        controller = new TaskController(taskService, auditLogService, nodeRunRepository, taskAccessQueries);
        lenient().when(taskService.prepare(any(TaskCreateRequest.class), eq(42L)))
                .thenAnswer(invocation -> new TaskPreparation(invocation.getArgument(0), null));
        lenient().when(liteUsers.requireActive(42L)).thenReturn(activeUser(42L));
    }

    private org.springframework.test.web.servlet.MockMvc mvc() {
        return MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new GlobalExceptionHandler())
                .setCustomArgumentResolvers(new CurrentUserArgumentResolver(liteUsers))
                .build();
    }

    private Task taskOwnedBy(Long userId) {
        Task task = new Task();
        task.setId("task_x");
        task.setName("job");
        task.setCreatedBy(userId);
        return task;
    }

    @Test
    void collectionReadsDelegateToDatabaseAuthorization() {
        when(taskAccessQueries.page(42L, 1, null, null, null, null, null, 2, 10, ListQuery.EMPTY)).thenReturn(Page.empty());
        controller.page(1, null, null, null, null, null, java.util.Map.of(), 2, 10, user(42L));
        controller.agentJobs("agent-1", user(42L));
        verify(taskAccessQueries).page(42L, 1, null, null, null, null, null, 2, 10, ListQuery.EMPTY);
        verify(taskAccessQueries).agentJobs(42L, "agent-1");
    }

    @Test
    void anotherAccountCanReadHistoricalTargetsEvenWithoutJobsOrLiveIdentity() throws Exception {
        Task task = taskOwnedBy(99L);
        task.setTargetAgentIds("[\"agent-1\",\"agent-2\"]");
        task.setTotalCount(2);
        when(taskAccessQueries.detail(42L, "task_x"))
                .thenReturn(Optional.of(new TaskDetailVO(task, List.of(), null)));

        var detail = getDetail();
        assertThat(detail.required("task").required("createdBy").asLong()).isEqualTo(99L);
        assertThat(detail.required("task").required("totalCount").asInt()).isEqualTo(2);
        assertThat(detail.required("jobs").isArray()).isTrue();
        assertThat(detail.required("jobs").size()).isZero();
        assertThat(detail.path("workflowSource").isObject()).isFalse();
        verifyNoInteractions(taskService);
    }

    @Test
    void workflowDetailIncludesTheOriginatingRunNodeAndAttempt() throws Exception {
        Task task = taskOwnedBy(42L);
        task.setSource("workflow");
        Job job = new Job();
        job.setAgentId("agent-1");
        when(taskAccessQueries.detail(42L, "task_x"))
                .thenReturn(Optional.of(new TaskDetailVO(task, List.of(job), null)));
        WorkflowNodeRun node = new WorkflowNodeRun();
        node.setRunId("run-2");
        node.setNodeKey("check");
        node.setAttempt(3);
        when(nodeRunRepository.findByTaskId("task_x")).thenReturn(List.of(node));

        var detail = getDetail();
        assertThat(detail.at("/jobs/0/agentId").asText()).isEqualTo("agent-1");
        var origin = detail.required("workflowSource");
        assertThat(origin.required("runId").asText()).isEqualTo("run-2");
        assertThat(origin.required("nodeKey").asText()).isEqualTo("check");
        assertThat(origin.required("attempt").asInt()).isEqualTo(3);
    }

    @Test
    void unavailableDetailDoesNotReadConfirmationOrWorkflow() {
        when(taskAccessQueries.detail(42L, "task_x")).thenReturn(Optional.empty());
        assertThatThrownBy(() -> controller.detail("task_x", user(42L)))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getCode()).isEqualTo(404));
        verifyNoInteractions(taskService, nodeRunRepository);
    }

    @Test
    void ownPlaceholderIncludesConfirmationAfterDispatch() {
        var task = taskOwnedBy(42L);
        task.setStatus(0);
        task.setSource("ai_auto");
        task.setRiskLevel("HIGH");
        when(taskAccessQueries.detail(42L, "task_x")).thenReturn(Optional.of(new TaskDetailVO(task, List.of(), null)));
        var summary = new TaskDetailVO.Confirmation("grant", "confirmed", "actual", null, false, 42L, List.of(), 60, "preview",
                "ai_auto", null, new TaskDetailVO.SignedIntent(null, "HIGH"));
        when(taskService.confirmationSummary("task_x")).thenReturn(summary);
        assertThat(controller.detail("task_x", user(42L)).getData().getConfirmation()).isSameAs(summary);
        var mismatched = new TaskDetailVO.Confirmation("grant", "pending", null, null, true, 99L, List.of(), 60, "private",
                "ai_auto", null, summary.intent());
        when(taskAccessQueries.detail(42L, "task_x")).thenReturn(Optional.of(new TaskDetailVO(task, List.of(), null)));
        when(taskService.confirmationSummary("task_x")).thenReturn(mismatched);
        assertThat(controller.detail("task_x", user(42L)).getData().getConfirmation()).isNull();
    }

    private JsonNode getDetail() throws Exception {
        var response = mvc().perform(get("/api/v1/task/task_x").principal(auth(42L)))
                .andExpect(status().isOk()).andReturn().getResponse();
        var data = mapper.readTree(response.getContentAsByteArray()).required("data");
        assertThat(data.at("/task/id").asText()).isEqualTo("task_x");
        verify(liteUsers).requireActive(42L);
        return data;
    }

    private static Stream<Arguments> riskyScripts() {
        return Stream.of(
                Arguments.of(RiskLevel.MEDIUM, "echo hi\nrm -f /tmp/" + SECRET + "\nkill 1234"),
                Arguments.of(RiskLevel.HIGH, "shutdown -h now # " + SECRET),
                Arguments.of(RiskLevel.BANNED, "rm -rf /tmp/" + SECRET)
        );
    }

    private String postCreate(TaskCreateRequest request) throws Exception {
        return mvc()
                .perform(post("/api/v1/task")
                        .principal(auth(42L))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(request)))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    private TaskCreateRequest requestWithScript(String script) {
        TaskCreateRequest request = new TaskCreateRequest();
        request.setName("risky");
        request.setScriptContent(script);
        request.setAgentIds(List.of("ag_1"));
        return request;
    }

    @ParameterizedTest
    @MethodSource("riskyScripts")
    @DisplayName("create：真实风险引擎各非 LOW 等级的完整 449 JSON 不回显命令")
    void create_realRiskAssessment_doesNotExposeCommand(RiskLevel level, String script) throws Exception {
        AgenticConfigService config = mock(AgenticConfigService.class);
        when(config.getStringSet(anyString(), eq(Collections.emptySet()))).thenReturn(Collections.emptySet());
        RiskAssessment assessment = new CommandRiskEngine(config).assessScript(script);
        assertThat(assessment.getOverallRisk()).isEqualTo(level);
        if (level != RiskLevel.BANNED) {
            assertThat(assessment.getCommandRisks()).extracting(CommandRisk::getCommand)
                    .anySatisfy(command -> assertThat(command).contains(SECRET));
        }
        when(taskService.prepare(any(TaskCreateRequest.class), eq(42L)))
                .thenAnswer(invocation -> new TaskPreparation(invocation.getArgument(0), assessment));

        String json = postCreate(requestWithScript(script));
        JsonNode body = mapper.readTree(json);

        assertThat(body.path("code").asInt()).isEqualTo(449);
        assertThat(body.required("message").textValue()).isNotBlank()
                .isEqualTo(body.at("/data/explanation").textValue());
        assertThat(body.path("data").path("overallRisk").asText()).isEqualTo(level.name());
        assertThat(body.path("data").path("bannedMatches").isArray()).isTrue();
        assertThat(body.path("data").path("bannedMatches").size()).isZero();
        assertThat(body.path("data").size()).isEqualTo(3);
        assertThat(body.path("data").has("commandRisks")).isFalse();
        assertThat(json).doesNotContain(script, SECRET);
        verify(taskService, never()).createAndDispatch(any(), any());
    }

    @ParameterizedTest
    @EnumSource(value = RiskLevel.class, names = {"MEDIUM", "HIGH", "BANNED"})
    @DisplayName("create：不得信任风险说明、原因或自定义匹配中的任意文本")
    void create_untrustedAssessmentFields_areNotSerialized(RiskLevel level) throws Exception {
        String script = "run " + SECRET;
        RiskAssessment assessment = RiskAssessment.builder()
                .overallRisk(level)
                .commandRisks(List.of(CommandRisk.builder().command(script).level(level)
                        .reason("REASON_SECRET_123").build()))
                .bannedMatches(List.of("MATCH_SECRET_123", script))
                .explanation("EXPLANATION_SECRET_123 " + script)
                .build();
        when(taskService.prepare(any(TaskCreateRequest.class), eq(42L)))
                .thenAnswer(invocation -> new TaskPreparation(invocation.getArgument(0), assessment));

        String json = postCreate(requestWithScript(script));
        JsonNode body = mapper.readTree(json);

        assertThat(body.path("code").asInt()).isEqualTo(449);
        assertThat(body.path("data").path("overallRisk").asText()).isEqualTo(level.name());
        assertThat(body.path("data").path("bannedMatches").isArray()).isTrue();
        assertThat(body.path("data").path("bannedMatches").size()).isZero();
        assertThat(json).doesNotContain(script, SECRET, "REASON_SECRET_123",
                "MATCH_SECRET_123", "EXPLANATION_SECRET_123");
        verify(taskService, never()).createAndDispatch(any(), any());
    }

    @Test
    @DisplayName("create：自定义封禁规则可等于命令或含敏感参数，不得回显")
    void create_customBannedMatches_areNotExposed() throws Exception {
        String script = "deploy --token=" + SECRET;
        AgenticConfigService config = mock(AgenticConfigService.class);
        when(config.getStringSet("ai.risk.banned-commands", Collections.emptySet()))
                .thenReturn(Set.of(script, SECRET));
        RiskAssessment assessment = new CommandRiskEngine(config).assessScript(script);
        assertThat(assessment.getOverallRisk()).isEqualTo(RiskLevel.BANNED);
        assertThat(assessment.getBannedMatches()).contains(script, SECRET);
        assertThat(assessment.getExplanation()).contains(script, SECRET);
        when(taskService.prepare(any(TaskCreateRequest.class), eq(42L)))
                .thenAnswer(invocation -> new TaskPreparation(invocation.getArgument(0), assessment));

        String json = postCreate(requestWithScript(script));
        JsonNode body = mapper.readTree(json);

        assertThat(body.path("code").asInt()).isEqualTo(449);
        assertThat(body.path("data").path("overallRisk").asText()).isEqualTo("BANNED");
        assertThat(body.path("data").path("bannedMatches").size()).isZero();
        assertThat(json).doesNotContain(script, SECRET);
        verify(taskService, never()).createAndDispatch(any(), any());
    }

    @Test
    @DisplayName("create：内置模式等于整条命令时也不得回显")
    void create_builtinBannedPatternEqualToCommand_isNotExposed() throws Exception {
        String script = "rm -rf /";
        AgenticConfigService config = mock(AgenticConfigService.class);
        when(config.getStringSet("ai.risk.banned-commands", Collections.emptySet()))
                .thenReturn(Collections.emptySet());
        RiskAssessment assessment = new CommandRiskEngine(config).assessScript(script);
        assertThat(assessment.getBannedMatches()).contains(script);
        when(taskService.prepare(any(TaskCreateRequest.class), eq(42L)))
                .thenAnswer(invocation -> new TaskPreparation(invocation.getArgument(0), assessment));

        String json = postCreate(requestWithScript(script));

        assertThat(mapper.readTree(json).path("code").asInt()).isEqualTo(449);
        assertThat(json).doesNotContain(script);
        verify(taskService, never()).createAndDispatch(any(), any());
    }

    @Test
    @DisplayName("create：库脚本的参数替换后仍不得泄露")
    void create_savedScriptWithParameters_doesNotExposeResolvedCommand() throws Exception {
        String resolved = "shutdown -h now # " + SECRET;
        when(taskService.prepare(any(TaskCreateRequest.class), eq(42L)))
                .thenAnswer(invocation -> new TaskPreparation(invocation.getArgument(0),
                        RiskAssessment.of(RiskLevel.HIGH,
                                List.of(CommandRisk.builder().command(resolved).level(RiskLevel.HIGH).build()))));
        TaskCreateRequest request = requestWithScript(null);
        request.setScriptId(101L);
        request.setParameters(Map.of("TOKEN", SECRET));

        String json = postCreate(request);

        assertThat(mapper.readTree(json).path("code").asInt()).isEqualTo(449);
        assertThat(json).doesNotContain(resolved, SECRET);
        verify(taskService).prepare(any(TaskCreateRequest.class), eq(42L));
        verify(taskService, never()).createAndDispatch(any(), any());
    }

    @Test
    void prepareFailureIsPropagatedBeforeDispatch() {
        TaskCreateRequest request = requestWithScript("echo {{A}} {{B}}");
        request.setParameters(Map.of("A", "one"));
        var failure = new BusinessException(400, "Missing parameter values");
        when(taskService.prepare(request, 42L)).thenThrow(failure);
        assertThatThrownBy(() -> controller.create(request, user(42L), new MockHttpServletRequest()))
                .isSameAs(failure);
        verify(taskService, never()).createAndDispatch(any(), any());
        verifyNoInteractions(auditLogService);
    }

    @Test
    void approvalDoesNotAssessOrSaveInaccessibleLibraryScript() {
        TaskCreateRequest request = requestWithScript(null);
        request.setScriptId(101L);
        request.setParameters(Map.of("TOKEN", "secret"));
        when(taskService.submitForConfirmation(eq(request), eq(42L), eq("manual"), any()))
                .thenThrow(new BusinessException(404, "Script not found"));
        assertThatThrownBy(() -> controller.submitForApproval(request, user(42L), mock(jakarta.servlet.http.HttpServletRequest.class)))
                .isInstanceOf(BusinessException.class)
                .satisfies(e -> assertThat(((BusinessException) e).getCode()).isEqualTo(404));
        verify(taskService, never()).prepare(any(), any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"assessment", "dispatch"})
    @DisplayName("create：下游 449 异常消息不得回显命令")
    void create_downstream449Exception_doesNotExposeMessage(String source) throws Exception {
        String script = "echo " + SECRET;
        BusinessException failure = new BusinessException(449, "封禁规则: " + script);
        if (source.equals("assessment")) {
            when(taskService.prepare(any(TaskCreateRequest.class), eq(42L))).thenThrow(failure);
        } else {
            when(taskService.prepare(any(TaskCreateRequest.class), eq(42L)))
                    .thenAnswer(invocation -> new TaskPreparation(invocation.getArgument(0),
                            RiskAssessment.of(RiskLevel.LOW, List.of())));
            when(taskService.createAndDispatch(any(), eq(42L))).thenThrow(failure);
        }

        String json = postCreate(requestWithScript(script));

        assertThat(mapper.readTree(json).path("code").asInt()).isEqualTo(449);
        assertThat(json).doesNotContain(script, SECRET);
    }

    @Test
    @DisplayName("create：非 449 业务异常保持原有行为")
    void create_otherBusinessException_isNotChanged() {
        String script = "echo hi";
        BusinessException failure = new BusinessException(400, "Invalid task");
        when(taskService.createAndDispatch(any(), eq(42L))).thenThrow(failure);

        assertThatThrownBy(() -> controller.create(requestWithScript(script), user(42L),
                new MockHttpServletRequest())).isSameAs(failure);
    }

    @Test
    @DisplayName("create：风险等级缺失时仍以安全说明拒绝")
    void create_missingRiskLevel_stillReturnsSafe449() throws Exception {
        String script = "run " + SECRET;
        when(taskService.prepare(any(TaskCreateRequest.class), eq(42L)))
                .thenAnswer(invocation -> new TaskPreparation(invocation.getArgument(0),
                        RiskAssessment.builder().explanation(script).bannedMatches(List.of(script)).build()));

        String json = postCreate(requestWithScript(script));
        JsonNode body = mapper.readTree(json);

        assertThat(body.path("code").asInt()).isEqualTo(449);
        assertThat(body.path("data").path("overallRisk").isNull()).isTrue();
        assertThat(body.at("/data/explanation").textValue()).isNotBlank();
        assertThat(json).doesNotContain(script, SECRET);
        verify(taskService, never()).createAndDispatch(any(), any());
    }

    @Test
    @DisplayName("create：LOW 脚本正常派发，createdBy 是真实用户")
    void create_lowScript_isDispatchedWithRealUser() {
        when(taskService.prepare(any(TaskCreateRequest.class), eq(42L)))
                .thenAnswer(invocation -> new TaskPreparation(invocation.getArgument(0),
                        RiskAssessment.of(RiskLevel.LOW, List.of())));
        when(taskService.createAndDispatch(any(), eq(42L))).thenReturn(taskOwnedBy(42L));
        TaskCreateRequest request = new TaskCreateRequest();
        request.setName("safe");
        request.setScriptContent("echo hi");
        request.setAgentIds(List.of("ag_1"));

        R<?> result = controller.create(request, user(42L), new MockHttpServletRequest());

        assertThat(result.getCode()).isEqualTo(200);
        verify(taskService).createAndDispatch(any(), eq(42L));
    }

}
