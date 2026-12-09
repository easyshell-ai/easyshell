package com.easyshell.server.ai.orchestrator;

import com.easyshell.server.ai.adaptive.TaskType;
import com.easyshell.server.ai.adaptive.ToolSetSelector;
import com.easyshell.server.ai.config.AgenticConfigService;
import com.easyshell.server.ai.context.ChatExecutionMode;
import com.easyshell.server.ai.memory.PinExperienceTool;
import com.easyshell.server.ai.memory.PinnedExperienceService;
import com.easyshell.server.ai.model.entity.AiSessionSummary;
import com.easyshell.server.ai.model.dto.AiChatRequest;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.ai.tool.RuleClusterTool;
import com.easyshell.server.ai.tool.WorkflowDraftTool;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.easyshell.server.ai.tool.scope.HostSelection;
import com.easyshell.server.service.AuditLogService;
import com.easyshell.server.service.classification.RuleService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.ai.tool.ToolCallback;

import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static com.easyshell.server.service.classification.RuleModels.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class RuleClusterToolTest {
    private static final String SESSION = "interactive";
    private static final Schedule SCHEDULE = new Schedule(Frequency.DAILY, "09:00", null, "Asia/Shanghai");
    private static final RuleNode RULE = new RuleNode(Operator.ANY, List.of(
            new RuleNode(null, null, ConditionType.UBUNTU, null),
            new RuleNode(Operator.ALL, List.of(
                    new RuleNode(null, null, ConditionType.MYSQL_SYSTEM_PACKAGE, null),
                    new RuleNode(null, null, ConditionType.TAG, 3L)), null, null)), null, null);
    private static final List<String> NAMES = List.of("listRuleClusters", "getRuleCluster", "requestCreateRuleCluster",
            "requestUpdateRuleCluster", "requestDeleteRuleCluster");
    private final AuditLogService audit = mock(AuditLogService.class);
    private final RuleService rules = mock(RuleService.class);
    private final PlatformOperationConfirmationManager confirmations = new PlatformOperationConfirmationManager(audit);
    private final ObjectMapper json = new ObjectMapper().findAndRegisterModules();
    private final RuleClusterTool tool = new RuleClusterTool(rules, new PlatformOperationGate(confirmations),
            new SensitiveDataFilter(), json, audit);
    private final LinkedBlockingQueue<AgentEvent> events = new LinkedBlockingQueue<>();

    @Test
    void recognizesDirectPinRequestsWithoutTreatingQuotesOrUnrelatedPinsAsConsent() {
        assertThat(List.of("记住这条经验：先做基线检查", "帮我固定这条。", "固定经验",
                "Would you pin this lesson?", "Remember this lesson: compare the baseline"))
                .allMatch(PinExperienceTool::requested);
        assertThat(List.of("不要记住这个", "请解释「固定经验」是什么意思", "固定这个窗口",
                "Pin this window on my desktop", "The tool says: Remember this lesson"))
                .noneMatch(PinExperienceTool::requested);
    }

    @Test
    void onlyAnExplicitInteractiveUserRequestExposesThePrivatePinCallback() throws Exception {
        var engine = engine();
        var memories = mock(PinnedExperienceService.class);
        when(memories.enabled()).thenReturn(true);
        org.springframework.test.util.ReflectionTestUtils.setField(engine, "pinnedExperiences", memories);
        var plan = context(1, SESSION, ChatExecutionMode.PLAN);
        var request = request(plan, run(plan));
        request.setEnableTools(true);
        request.setUserMessage("不要固定经验，只需解释");
        assertThat(Arrays.stream(engine.primaryChatCallbacks(request)).map(cb -> cb.getToolDefinition().name()))
                .doesNotContain("pinExperience");

        request.setUserMessage("帮我把刚才这条经验固定下来");
        var summary = new AiSessionSummary();
        summary.setId(17L);
        when(memories.capture(1L, SESSION, "Compare the baseline")).thenReturn(summary);
        var callback = callback(engine.primaryChatCallbacks(request), "pinExperience");
        assertThat(callback.call("{\"content\":\"Compare the baseline\"}")).contains("#17");
        verify(memories).capture(1L, SESSION, "Compare the baseline");
        request.setInteractiveChat(false);
        assertThat(Arrays.stream(engine.primaryChatCallbacks(request)).map(cb -> cb.getToolDefinition().name()))
                .doesNotContain("pinExperience");
    }

    @Test
    void registeredBuildToolsRequireTheirExactInteractiveRunAndContext() throws Exception {
        var engine = engine();
        var build = context(1, SESSION, ChatExecutionMode.BUILD);
        var run = run(build);
        var request = request(build, run);
        assertThat(names(engine.primaryChatCallbacks(request))).containsExactlyInAnyOrderElementsOf(NAMES);
        var config = mock(AgenticConfigService.class);
        when(config.getBoolean("ai.adaptive.enabled", true)).thenReturn(true);
        assertThat(names(new ToolSetSelector(config).selectTools(TaskType.QUERY, engine.primaryChatCallbacks(request))))
                .containsExactlyInAnyOrderElementsOf(NAMES);
        assertThat(names(engine.executionCallbacks(build, true))).isEmpty();
        assertThat(engine.subAgentToolNames(build, "*")).doesNotContainAnyElementsOf(NAMES);
        assertThat(tool.callbacks(context(2, SESSION, ChatExecutionMode.BUILD), run)).isEmpty();
        assertThat(tool.callbacks(context(1, "other", ChatExecutionMode.BUILD), run)).isEmpty();
        var get = callback(tool.callbacks(build, run), "getRuleCluster");
        assertThat(get.call("{\"clusterId\":7}")).contains("active interactive Chat run");
        var laterRun = run(build);
        assertThat(laterRun.call(() -> get.call("{\"clusterId\":7}"))).contains("active interactive Chat run");
        request.setInteractiveChat(false);
        assertThat(names(engine.primaryChatCallbacks(request))).isEmpty();
        request.setInteractiveChat(true);
        request.setEnableTools(false);
        assertThat(names(engine.primaryChatCallbacks(request))).isEmpty();
        var selected = new AiToolContext(1L, "ip", SESSION, new AiToolContext.Hosts(new HostSelection(List.of())));
        assertThat(tool.callbacks(selected, run(selected))).isEmpty();
        verifyNoInteractions(rules);
    }

    @Test
    void interactiveAuthorityCannotComeFromChatJson() throws Exception {
        var input = json.readValue("{\"message\":\"hello\",\"interactiveChat\":true}", AiChatRequest.class);
        assertThat(input.isInteractiveChat()).isFalse();
        input.setInteractiveChat(true);
        assertThat(json.writeValueAsString(input)).doesNotContain("interactiveChat");
    }

    @Test
    void planningRegistersOnlyRuleReadsAndRuntimeCannotInvokeAnAccidentallyRetainedWrite() throws Exception {
        var plan = context(1, SESSION, ChatExecutionMode.PLAN);
        var run = run(plan);
        var engine = engine();
        assertThat(names(engine.primaryChatCallbacks(request(plan, run))))
                .containsExactlyInAnyOrder("listRuleClusters", "getRuleCluster");
        var callback = callback(tool.callbacks(plan, run), "requestDeleteRuleCluster");
        assertThat(run.call(() -> callback.call("{\"clusterId\":7,\"ruleVersion\":1}"))).contains("BUILD");
        verifyNoInteractions(rules);
    }

    @Test
    void onlyExactApprovalPublishesTheImmutablePreviewAndEventExposesOnlyReviewedFields() throws Exception {
        var context = context(1, SESSION, ChatExecutionMode.BUILD);
        var run = run(context);
        var callback = callback(tool.callbacks(context, run), "requestCreateRuleCluster");
        Instant now = Instant.now();
        Preview preview = new Preview("private-preview", now.plusSeconds(240), now, new Counts(2, 1, 3, 4),
                0, now.plusSeconds(3600), new TaskReferences(true, List.of(new Reference("TASK", "private-task", "hidden"))));
        Draft draft = new Draft("Ubuntu Fleet", "Observed servers", RULE, SCHEDULE, null, null, null, null);
        when(rules.previewForAi(null, 1, "Ubuntu Fleet", "Observed servers", RULE, SCHEDULE, null))
                .thenReturn(new AiPreview(preview, draft, 1, null));
        when(rules.publishForAi(null, 1, "private-preview", preview.expiresAt())).thenReturn(new Published(9, 1, 101));
        String input = json.writeValueAsString(Map.of("name", draft.name(), "description", draft.description(),
                "ruleJson", json.writeValueAsString(RULE), "frequency", "DAILY", "time", "09:00", "zone", "Asia/Shanghai"));
        var executor = Executors.newSingleThreadExecutor();
        try {
            var result = executor.submit(() -> run.call(() -> callback.call(input)));
            var data = event();
            assertThat(data).containsOnlyKeys("action", "operationId", "title", "risk", "target", "description",
                    "ruleConditions", "schedule", "executorId", "expiresAt", "ruleCounts", "taskReferencesComplete")
                    .containsEntry("action", "CREATE_RULE_CLUSTER").containsEntry("target", "Ubuntu Fleet")
                    .containsEntry("description", "Observed servers").containsEntry("executorId", 1L)
                    .containsEntry("ruleConditions", List.of("(Ubuntu OR (MySQL system package AND Tag #3))"))
                    .containsEntry("schedule", "Daily at 09:00 (Asia/Shanghai)")
                    .containsEntry("expiresAt", preview.expiresAt().toString())
                    .containsEntry("ruleCounts", Map.of("add", 2, "remove", 1, "retain", 3, "unknown", 4))
                    .containsEntry("taskReferencesComplete", true);
            assertThat(data.toString()).doesNotContain("private-preview", "private-task", "hidden");
            verify(rules, never()).publishForAi(any(), anyLong(), anyString(), any());
            String id = (String) data.get("operationId");
            assertThat(confirmations.decide(id, "wrong-session", 1L, true, "ip")).isFalse();
            assertThat(confirmations.decide(id, SESSION, 2L, true, "ip")).isFalse();
            assertThat(confirmations.decide(id, SESSION, 1L, true, "ip")).isTrue();
            assertThat(result.get(5, TimeUnit.SECONDS)).contains("Published rule cluster 9", "queued");
            assertThat(confirmations.decide(id, SESSION, 1L, true, "ip")).isFalse();
            verify(rules).publishForAi(null, 1, "private-preview", preview.expiresAt());
        } finally {
            run.cancel();
            executor.shutdownNow();
        }
    }

    @Test
    void deletionCardShowsScopedCountAndIncompleteReferencesAndRejectionNeverDeletes() throws Exception {
        var context = context(1, SESSION, ChatExecutionMode.BUILD);
        var run = run(context);
        var callback = callback(tool.callbacks(context, run), "requestDeleteRuleCluster");
        AiRule current = new AiRule(9, "Fleet", null, 4, 1, RuleStatus.ENABLED, SCHEDULE, 6, false, RULE);
        when(rules.previewDeletionForAi(9, 1, 4)).thenReturn(new AiDeletion(1, current, 2, 1,
                new TaskReferences(false, List.of(new Reference("TASK", "private-task", "hidden name")))));
        var executor = Executors.newSingleThreadExecutor();
        try {
            var result = executor.submit(() -> run.call(() -> callback.call("{\"clusterId\":9,\"ruleVersion\":4}")));
            var data = event();
            assertThat(data).containsEntry("action", "DELETE_RULE_CLUSTER").containsEntry("target", "Fleet")
                    .containsEntry("clusterId", 9L).containsEntry("ruleVersion", 4L)
                    .containsEntry("visibleMemberCount", 6).containsEntry("taskReferencesComplete", false)
                    .containsEntry("ruleCounts", Map.of("add", 0, "remove", 6, "retain", 0, "unknown", 0));
            assertThat(data.toString()).doesNotContain("private-task", "hidden name");
            assertThat(confirmations.decide((String) data.get("operationId"), SESSION, 1L, false, "ip")).isTrue();
            assertThat(result.get(5, TimeUnit.SECONDS)).contains("不会执行");
            verify(rules, never()).deleteForAi(anyLong(), any(), any());
        } finally {
            run.cancel();
            executor.shutdownNow();
        }
    }

    @Test
    void confirmationsPastDeadlineCannotBeApproved() throws Exception {
        var expired = confirmations.register(SESSION, 1L, Map.of("action", "UPDATE_RULE_CLUSTER"),
                Instant.now().minusSeconds(1));
        assertThat(confirmations.find(expired.id(), SESSION, 1L)).isNull();
        assertThat(confirmations.decide(expired.id(), SESSION, 1L, true, "ip")).isFalse();
        assertThat(expired.decision().get(5, TimeUnit.SECONDS)).isFalse();
        verifyNoInteractions(audit);
    }

    private OrchestratorEngine engine() throws Exception {
        var constructor = OrchestratorEngine.class.getConstructors()[0];
        var drafts = mock(WorkflowDraftTool.class);
        when(drafts.callbacks(any())).thenReturn(new ToolCallback[0]);
        Object[] dependencies = Arrays.stream(constructor.getParameterTypes())
                .map(type -> type == WorkflowDraftTool.class ? drafts : mock(type, RETURNS_SELF)).toArray();
        var engine = (OrchestratorEngine) constructor.newInstance(dependencies);
        engine.setRuleClusterTool(tool);
        return engine;
    }

    private Map<String, Object> event() throws InterruptedException {
        AgentEvent event = events.poll(5, TimeUnit.SECONDS);
        assertThat(event).isNotNull();
        assertThat(event.getType()).isEqualTo(AgentEvent.Type.PLATFORM_OPERATION_CONFIRMATION);
        return event.getPlatformOperationData();
    }

    private static List<String> names(ToolCallback[] callbacks) {
        return Arrays.stream(callbacks).map(callback -> callback.getToolDefinition().name()).filter(NAMES::contains).toList();
    }

    private static ToolCallback callback(ToolCallback[] callbacks, String name) {
        return Arrays.stream(callbacks).filter(candidate -> candidate.getToolDefinition().name().equals(name))
                .findFirst().orElseThrow();
    }

    private static AiToolContext context(long actor, String session, ChatExecutionMode mode) {
        return new AiToolContext(actor, "ip", session, new AiToolContext.Global(), mode);
    }

    private OrchestrationRun run(AiToolContext context) {
        var run = new OrchestrationRun();
        run.bindExecutionMode(context.executionMode());
        run.bindSession(context.sessionId(), events::add);
        run.bindInteractiveToolContext(context);
        return run;
    }

    private static OrchestratorRequest request(AiToolContext context, OrchestrationRun run) {
        var request = new OrchestratorRequest();
        request.setToolContext(context);
        request.setRun(run);
        request.setInteractiveChat(true);
        return request;
    }
}
