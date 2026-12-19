package com.easyshell.server.ai.action;

import com.easyshell.server.ai.capability.CapabilityRegistry;
import com.easyshell.server.ai.capability.TurnToolContext;
import com.easyshell.server.ai.context.ChatExecutionMode;
import com.easyshell.server.ai.ops.ChatOpsPlan;
import com.easyshell.server.ai.orchestrator.OrchestrationRun;
import com.easyshell.server.ai.orchestrator.OrchestratorRequest;
import com.easyshell.server.ai.service.HumanTurnProof;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class ChatOpsPlanTest {
    private final BusinessDrafts drafts = mock(BusinessDrafts.class);
    private final OrchestratorRequest request = new OrchestratorRequest();

    private TurnToolContext registered(String text) {
        request.setUserId(14L);
        request.setSessionId("session");
        request.setRun(new OrchestrationRun("run"));
        request.setSiteInteractive(true);
        request.setUserMessage(text);
        request.setToolContext(new AiToolContext(14L, null, "session", new AiToolContext.Global()));
        var proofs = mock(HumanTurnProof.class);
        when(proofs.offerDraft(request)).thenReturn(new HumanTurnProof.Proof(14, "session", "turn", "run", "key", 8, text));
        var registry = new CapabilityRegistry(ChatExecutionMode.BUILD, CapabilityRegistry.ScopeKind.GLOBAL);
        new BusinessFormTools(proofs, drafts, List.of(new ChatOpsPlan())).register(registry, request);
        return new TurnToolContext(registry, true, null);
    }

    @ParameterizedTest
    @ValueSource(strings = {"给这个主机新建运维计划", "帮我给这台主机建个运维计划吧", "以后帮我盯着 CPU",
            "幫我給這台主機建立維運計畫。", "Create an operations plan for this host.", "Alert me when the service is slow",
            "選択したホストの運用計画を作成してください。", "선택한 호스트의 운영 계획을 생성해 주세요.",
            "Создай план обслуживания для выбранного хоста.", "Erstelle einen Betriebsplan für den ausgewählten Host.",
            "Crée un plan d’exploitation pour l’hôte sélectionné.", "Crea un plan de operaciones para el host seleccionado.",
            "Crie um plano de operações para o host selecionado.", "Keep an eye on CPU usage on this host.",
            "以後幫我留意這台主機的 CPU。", "CPU 使用率を監視してください。", "이 호스트의 CPU 사용률을 지켜보다가 알려 주세요.",
            "Überwache die CPU dieses Hosts.", "Surveille le processeur de cet hôte.", "Vigila la CPU de este host.",
            "Monitore a CPU deste host.", "Следи за загрузкой процессора на этом хосте."})
    void modelCanBindTheSamePlanAcrossLanguagesWithoutStartingAJob(String text) {
        var turn = registered(text);
        assertThat(turn.freeze().names()).doesNotContain("prepareOpsPlan");
        turn.freeze().dispatch().get("manageTools").call("{\"operation\":\"bind\",\"ids\":[\"prepareOpsPlan\"]}");
        var callback = turn.freeze().dispatch().get("prepareOpsPlan");
        assertThat(callback.getToolDefinition().description()).contains("AI 运维", "one-time");
        assertThat(callback.getToolDefinition().inputSchema()).contains("\"objective\"", "\"name\"")
                .doesNotContain("autoApprove", "enabled", "autoConfigure", "scope");
        verifyNoInteractions(drafts);
    }

    @Test
    void onlyThePlanToolAcceptsAnExclusiveOnlineSelector() {
        var turn = registered("Monitor");
        turn.freeze().dispatch().get("manageTools").call("{\"operation\":\"bind\",\"ids\":[\"prepareOpsPlan\"]}");
        var plan = ((BusinessFormTools.Preparation) turn.freeze().dispatch().get("prepareOpsPlan")).atStep(1);
        assertThat(plan.getToolDefinition().inputSchema()).contains("\"targetSelector\"", "\"enum\":[\"ONLINE\",\"NETWORK\"]")
                .doesNotContain("targetSource", "targetIds");
        assertThat(new FormalInvestigation().forms()).allSatisfy(form ->
                assertThat(form.definition().inputSchema()).doesNotContain("targetSelector"));
        for (String invalid : List.of("null", "true", "1", "[]", "{}", "\"online\"", "\"ONLINE \"", "\"ALL\"")) {
            assertThat(plan.call("{\"targetSelector\":" + invalid + "}")).as(invalid).contains("INVALID_ARGUMENTS");
        }
        for (String extra : List.of("\"host\":\"\"", "\"host\":\"h1\"", "\"targetSelector\":\"ONLINE\"", "\"targetSource\":\"MANUAL\"")) {
            assertThat(plan.call("{\"targetSelector\":\"ONLINE\"," + extra + "}")).as(extra).contains("INVALID_ARGUMENTS");
        }
        verifyNoInteractions(drafts);
        var network = ((BusinessFormTools.Preparation) turn.freeze().dispatch().get("prepareOpsPlan")).atStep(2);
        assertThat(network.call("{\"targetSelector\":\"NETWORK\",\"host\":\"h1\"}")).contains("INVALID_ARGUMENTS");
        assertThat(network.call("{\"targetSelector\":\"NETWORK\"}")).contains("PREPARED");
        verify(drafts).prepare(request, "OPS_PLAN", 2, Map.of("targetSelector", "NETWORK"));
        assertThat(plan.call("{\"targetSelector\":\"ONLINE\"}")).contains("PREPARED");
        verify(drafts).prepare(request, "OPS_PLAN", 1, Map.of("targetSelector", "ONLINE"));
    }

    @Test
    void manualConfigurationIsNavigationOnlyAndTakesNoModelArguments() {
        var turn = registered("我要自己配置监控规则");
        turn.freeze().dispatch().get("manageTools").call("{\"operation\":\"bind\",\"ids\":[\"openManualOpsPlan\"]}");
        var link = ((BusinessFormTools.Preparation) turn.freeze().dispatch().get("openManualOpsPlan")).atStep(1);
        assertThat(link.getToolDefinition().description()).contains("Navigation only");
        assertThat(link.call("{\"url\":\"/plan\"}")).contains("INVALID_ARGUMENTS");
        assertThat(link.call("{\"objective\":\"My rules\"}")).contains("INVALID_ARGUMENTS");
        assertThat(link.call("{\"targetSelector\":\"ONLINE\"}")).contains("INVALID_ARGUMENTS");
        assertThat(link.call("{}")).contains("PREPARED");
        verify(drafts).prepare(request, "MANUAL_PLAN", 1, Map.of());
        verifyNoMoreInteractions(drafts);
    }

    @Test
    void aPointInTimeQueryCanDiscoverTheModuleWithoutGettingAnUnrequestedPlan() {
        var turn = registered("现在 CPU 多高？");
        var first = turn.freeze();
        assertThat(first.names()).containsExactly("toolCatalog", "manageTools");
        assertThat(first.dispatch().get("manageTools").call("{\"operation\":\"bind\",\"ids\":[\"prepareOpsPlan\",\"openManualOpsPlan\"]}"))
                .contains("NEXT_STEP", "prepareOpsPlan", "openManualOpsPlan");
        assertThat(first.dispatch()).doesNotContainKey("prepareOpsPlan");
        var second = turn.freeze();
        assertThat(second.reasons()).containsEntry("prepareOpsPlan", "selected");
        verifyNoInteractions(drafts);
    }
}
