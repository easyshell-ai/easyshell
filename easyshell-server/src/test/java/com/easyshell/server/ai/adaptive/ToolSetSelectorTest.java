package com.easyshell.server.ai.adaptive;

import com.easyshell.server.ai.config.AgenticConfigService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("ToolSetSelector — task-based tool filtering")
class ToolSetSelectorTest {

    @ParameterizedTest
    @EnumSource(TaskType.class)
    void registeredCoordinationSurvivesWithoutAddingCapabilities(TaskType taskType) {
        when(configService.getBoolean(eq("ai.adaptive.enabled"), anyBoolean())).thenReturn(true);
        var callbacks = new ToolCallback[]{mockTool("listHosts"), mockTool("delegateTask"),
                mockTool("getTaskResult"), mockTool("customTool")};
        assertThat(selector.selectTools(taskType, callbacks))
                .extracting(callback -> callback.getToolDefinition().name())
                .contains("delegateTask", "getTaskResult");
        assertThat(selector.selectTools(taskType, new ToolCallback[]{mockTool("listHosts")}))
                .extracting(callback -> callback.getToolDefinition().name()).containsExactly("listHosts");
        if (taskType == TaskType.QUERY || taskType == TaskType.MONITOR || taskType == TaskType.GENERAL) {
            assertThat(selector.selectTools(taskType, callbacks))
                    .extracting(callback -> callback.getToolDefinition().name()).doesNotContain("customTool");
        }
    }

    @ParameterizedTest
    @EnumSource(TaskType.class)
    void registeredDraftToolsSurviveClassificationWithoutEmptyFallback(TaskType taskType) {
        when(configService.getBoolean(eq("ai.adaptive.enabled"), anyBoolean())).thenReturn(true);
        ToolCallback[] callbacks = {
                mockTool("listHosts"), mockTool("createWorkflowDraft"), mockTool("readWorkflow"),
                mockTool("validateWorkflowDefinition"), mockTool("saveWorkflowDraft"), mockTool("customTool")
        };
        assertThat(selector.selectTools(taskType, callbacks))
                .extracting(callback -> callback.getToolDefinition().name())
                .contains("createWorkflowDraft", "readWorkflow", "validateWorkflowDefinition", "saveWorkflowDraft");
        if (taskType == TaskType.QUERY || taskType == TaskType.MONITOR || taskType == TaskType.GENERAL) {
            assertThat(selector.selectTools(taskType, callbacks))
                    .extracting(callback -> callback.getToolDefinition().name()).doesNotContain("customTool");
        }
    }

    @ParameterizedTest
    @EnumSource(TaskType.class)
    void selectorNeverAddsUnregisteredDraftTools(TaskType taskType) {
        when(configService.getBoolean(eq("ai.adaptive.enabled"), anyBoolean())).thenReturn(true);
        assertThat(selector.selectTools(taskType, new ToolCallback[]{mockTool("listHosts")}))
                .extracting(callback -> callback.getToolDefinition().name()).containsExactly("listHosts");
    }

    @Mock
    private AgenticConfigService configService;

    private ToolSetSelector selector;

    @Test
    void retainsRegisteredToolsForOrdinaryNotificationAndInspectionRequests() {
        when(configService.getBoolean(eq("ai.adaptive.enabled"), anyBoolean())).thenReturn(true);
        var classifier = new TaskClassifier(configService, null);
        var registered = new ToolCallback[]{mockTool("listHosts"), mockTool("sendNotification"), mockTool("triggerScheduledTask")};
        assertThat(selector.selectTools(classifier.classify("请发一条通知"), registered))
                .extracting(callback -> callback.getToolDefinition().name()).contains("sendNotification");
        assertThat(selector.selectTools(classifier.classify("触发巡检"), registered))
                .extracting(callback -> callback.getToolDefinition().name()).contains("triggerScheduledTask");
        assertThat(selector.selectTools(classifier.classify("请发一条通知"), new ToolCallback[]{mockTool("listHosts")}))
                .extracting(callback -> callback.getToolDefinition().name()).containsExactly("listHosts");
    }

    @Test
    void retainsOnboardingFollowUpsWithoutAddingUnregisteredToolsOrEnablingTakeoverForQueries() {
        when(configService.getBoolean(eq("ai.adaptive.enabled"), anyBoolean())).thenReturn(true);
        var classifier = new TaskClassifier(configService, null);
        var hosts = mockTool("listHosts");
        var callbacks = new ToolCallback[]{hosts, mockTool("getHostProvisionStatus"), mockTool("takeoverHost")};

        assertThat(selector.selectTools(classifier.classify("查看进度"), callbacks))
                .extracting(callback -> callback.getToolDefinition().name())
                .containsExactly("listHosts", "getHostProvisionStatus");
        assertThat(selector.selectTools(classifier.classify("接管现有 Agent"), callbacks))
                .extracting(callback -> callback.getToolDefinition().name())
                .contains("takeoverHost");
        assertThat(selector.selectTools(classifier.classify("查看进度"), new ToolCallback[]{hosts}))
                .containsExactly(hosts);
    }

    @BeforeEach
    void setUp() {
        selector = new ToolSetSelector(configService);
    }

    private ToolCallback mockTool(String name) {
        ToolCallback cb = mock(ToolCallback.class);
        ToolDefinition td = mock(ToolDefinition.class);
        lenient().when(td.name()).thenReturn(name);
        lenient().when(cb.getToolDefinition()).thenReturn(td);
        return cb;
    }

    private ToolCallback[] allTools() {
        return new ToolCallback[]{
                mockTool("listHosts"),
                mockTool("executeScript"),
                mockTool("getDashboardStats"),
                mockTool("getTaskDetail"),
                mockTool("customTool")
        };
    }

    @Test
    void disabledAdaptive_returnsAllTools() {
        when(configService.getBoolean(eq("ai.adaptive.enabled"), anyBoolean())).thenReturn(false);
        ToolCallback[] result = selector.selectTools(TaskType.QUERY, allTools());
        assertThat(result).hasSize(5);
    }

    @Test
    void executeTask_returnsAllTools() {
        when(configService.getBoolean(eq("ai.adaptive.enabled"), anyBoolean())).thenReturn(true);
        ToolCallback[] result = selector.selectTools(TaskType.EXECUTE, allTools());
        assertThat(result).hasSize(5);
    }

    @Test
    void troubleshootTask_returnsAllTools() {
        when(configService.getBoolean(eq("ai.adaptive.enabled"), anyBoolean())).thenReturn(true);
        ToolCallback[] result = selector.selectTools(TaskType.TROUBLESHOOT, allTools());
        assertThat(result).hasSize(5);
    }

    @Test
    void deployTask_returnsAllTools() {
        when(configService.getBoolean(eq("ai.adaptive.enabled"), anyBoolean())).thenReturn(true);
        ToolCallback[] result = selector.selectTools(TaskType.DEPLOY, allTools());
        assertThat(result).hasSize(5);
    }

    @Test
    void queryTask_filtersToWhitelist() {
        when(configService.getBoolean(eq("ai.adaptive.enabled"), anyBoolean())).thenReturn(true);
        ToolCallback[] result = selector.selectTools(TaskType.QUERY, allTools());
        assertThat(result).extracting(cb -> cb.getToolDefinition().name())
                .contains("listHosts", "executeScript", "getDashboardStats", "getTaskDetail")
                .doesNotContain("customTool");
    }

    @Test
    void monitorTask_retainsExecuteScriptWhenWiredInBuildMode() {
        when(configService.getBoolean(eq("ai.adaptive.enabled"), anyBoolean())).thenReturn(true);
        ToolCallback[] result = selector.selectTools(TaskType.MONITOR, allTools());
        assertThat(result).extracting(cb -> cb.getToolDefinition().name())
                .contains("listHosts", "executeScript", "getDashboardStats", "getTaskDetail")
                .doesNotContain("customTool");
    }

    @Test
    void generalTask_filtersToWhitelist() {
        when(configService.getBoolean(eq("ai.adaptive.enabled"), anyBoolean())).thenReturn(true);
        ToolCallback[] result = selector.selectTools(TaskType.GENERAL, allTools());
        assertThat(result.length).isLessThan(5);
    }

    @Test
    void generalTaskKeepsClusterMutationsButQueryStaysReadOnly() {
        when(configService.getBoolean(eq("ai.adaptive.enabled"), anyBoolean())).thenReturn(true);
        ToolCallback[] callbacks = {
                mockTool("listHosts"), mockTool("getClusterDetail"),
                mockTool("requestAddClusterMembers"), mockTool("requestDeleteCluster")
        };
        assertThat(selector.selectTools(TaskType.GENERAL, callbacks))
                .extracting(callback -> callback.getToolDefinition().name())
                .contains("getClusterDetail", "requestAddClusterMembers", "requestDeleteCluster");
        assertThat(selector.selectTools(TaskType.QUERY, callbacks))
                .extracting(callback -> callback.getToolDefinition().name())
                .contains("getClusterDetail")
                .doesNotContain("requestAddClusterMembers", "requestDeleteCluster");
    }

    @Test
    void generalTaskKeepsAdvertisedLookupsAndCurrentScriptMutationName() {
        when(configService.getBoolean(eq("ai.adaptive.enabled"), anyBoolean())).thenReturn(true);
        ToolCallback[] callbacks = {
                mockTool("listHosts"), mockTool("addHost"), mockTool("requestRemoveHost"),
                mockTool("requestAddHostTag"), mockTool("requestCreateScript"), mockTool("createScript"),
                mockTool("getScriptDetail"), mockTool("getHostMetrics"), mockTool("queryAuditLogs"),
                mockTool("listScheduledTasks"), mockTool("getInspectReports"), mockTool("saveSecurityFindingScript")
        };
        assertThat(selector.selectTools(TaskType.GENERAL, callbacks))
                .extracting(callback -> callback.getToolDefinition().name())
                .contains("addHost", "requestRemoveHost", "requestAddHostTag", "requestCreateScript",
                        "getScriptDetail", "getHostMetrics", "queryAuditLogs", "listScheduledTasks",
                        "getInspectReports", "saveSecurityFindingScript")
                .doesNotContain("createScript");
        assertThat(selector.selectTools(TaskType.QUERY, callbacks))
                .extracting(callback -> callback.getToolDefinition().name())
                .contains("listHosts")
                .doesNotContain("addHost", "requestRemoveHost", "requestAddHostTag", "requestCreateScript");
    }

    @Test
    void monitorTask_filtersToMonitorWhitelist() {
        when(configService.getBoolean(eq("ai.adaptive.enabled"), anyBoolean())).thenReturn(true);
        ToolCallback[] result = selector.selectTools(TaskType.MONITOR, allTools());
        assertThat(result.length).isLessThan(5);
    }
}
