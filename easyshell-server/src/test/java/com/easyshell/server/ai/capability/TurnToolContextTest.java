package com.easyshell.server.ai.capability;

import com.easyshell.server.ai.action.BusinessDrafts;
import com.easyshell.server.ai.action.BusinessFormTools;
import com.easyshell.server.ai.action.FormalInvestigation;
import com.easyshell.server.ai.adaptive.TaskType;
import com.easyshell.server.ai.adaptive.ToolSetSelector;
import com.easyshell.server.ai.capability.TurnToolContext.Strategy;
import com.easyshell.server.ai.config.AgenticConfigService;
import com.easyshell.server.ai.context.ChatExecutionMode;
import com.easyshell.server.ai.context.PlanToolPolicy.Origin;
import com.easyshell.server.ai.ops.ChatOpsPlan;
import com.easyshell.server.ai.orchestrator.OrchestrationRun;
import com.easyshell.server.ai.orchestrator.OrchestratorRequest;
import com.easyshell.server.ai.service.HumanTurnProof;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class TurnToolContextTest {
    private static ToolCallback tool(String name, String description) {
        ToolCallback callback = mock(ToolCallback.class);
        when(callback.getToolDefinition()).thenReturn(ToolDefinition.builder().name(name)
                .description(description).inputSchema("{\"type\":\"object\"}").build());
        return callback;
    }

    private static CapabilityRegistry catalog() {
        return new CapabilityRegistry(ChatExecutionMode.BUILD, CapabilityRegistry.ScopeKind.GLOBAL);
    }

    @Test void onlyALivePrimaryMayOfferFormsAndNeitherStagingNorSuspensionCanRestoreThem() throws Exception {
        String name = "prepareSecurityInvestigation";
        var substitute = tool(name, "same name");
        var request = new OrchestratorRequest();
        request.setUserId(1L);
        request.setSessionId("chat");
        request.setToolContext(new AiToolContext(1L, null, "chat", new AiToolContext.Global()));
        request.setRun(new OrchestrationRun("run"));
        request.setUserMessage("Security");
        request.setSiteInteractive(true);
        var proofs = mock(HumanTurnProof.class);
        when(proofs.require(request)).thenReturn(new HumanTurnProof.Proof(1, "chat", "turn", "run", "digest", 1, "Security"));
        var drafts = mock(BusinessDrafts.class);
        var forms = new BusinessFormTools(proofs, drafts, List.of(new FormalInvestigation(), new ChatOpsPlan()));
        var registry = catalog();
        forms.register(registry, request);
        registry.register(Origin.BUSINESS_FORM, substitute);
        var bound = registry.callbacks()[0];
        assertThat(registry.callbacks()).hasSize(3).doesNotContain(substitute);
        assertThat(registry.planner().entries()).isEmpty();
        assertThat(registry.entries()).allSatisfy(entry -> {
            assertThat(entry.origin()).isEqualTo(Origin.BUSINESS_FORM);
            assertThat(entry.identity().effect()).isEqualTo(CapabilityRegistry.Effect.PREPARE);
            assertThat(entry.identity().scopeKind()).isEqualTo(CapabilityRegistry.ScopeKind.TURN);
        });
        var config = mock(AgenticConfigService.class);
        when(config.getBoolean("ai.adaptive.enabled", true)).thenReturn(true);
        var overrides = new ToolSetSelector(config).selectTools(TaskType.GENERAL, registry.callbacks());
        assertThat(overrides).containsExactly(registry.callbacks());
        var omitted = new TurnToolContext(registry, Strategy.STATIC, new ToolCallback[0], null);
        assertThat(omitted.mayPrepareForm(omitted.freeze(name))).isFalse();
        var limited = new TurnToolContext(registry, Strategy.PROGRESSIVE, null, null);
        var cold = limited.freeze("hello");
        assertThat(limited.mayPrepareForm(cold)).isTrue();
        for (int i = 0; i < 2; i++) {
            assertThat(cold.dispatch().get("findCapabilities").call("{\"query\":\"unobtainium\"}")).contains("NO_MATCH");
        }
        assertThat(limited.mayPrepareForm(limited.freeze("hello"))).isFalse();
        assertThat(limited.mayPrepareForm(limited.freeze(name))).isTrue();
        var json = new ObjectMapper();
        for (var strategy : List.of(Strategy.PROGRESSIVE, Strategy.STATIC, Strategy.ALL)) {
            var turn = new TurnToolContext(registry, strategy, overrides, null);
            var frozen = turn.freeze("主机安全");
            assertThat(frozen.names()).contains("findCapabilities", name);
            assertThat(frozen.dispatch().get(name)).isSameAs(bound);
            assertThat(turn.replay().names()).containsExactly("findCapabilities");
            assertThat(frozen.dispatch().get("findCapabilities").call("{\"query\":\"AI 运维\"}")).contains("prepareOpsPlan");
            var saved = json.readValue(json.writeValueAsString(turn.state()), TurnToolContext.State.class);
            var restored = new TurnToolContext(registry, strategy, overrides, saved);
            assertThat(restored.replay().names()).containsExactly("findCapabilities");
            assertThat(restored.freeze(name).names()).containsExactly("findCapabilities");
            assertThat(restored.mayPrepareForm(restored.freeze(name))).isFalse();
            assertThat(turn.narrow(frozen, true, false).names()).containsExactly("findCapabilities");
            assertThat(turn.freeze(name).names()).doesNotContain(name);
            assertThat(frozen.dispatch().get(name)).isSameAs(bound);
        }
        assertThat(new TurnToolContext(registry, Strategy.REGISTERED, null, null).names()).isEmpty();
        var plan = new CapabilityRegistry(ChatExecutionMode.PLAN, CapabilityRegistry.ScopeKind.GLOBAL);
        plan.register(Origin.BUSINESS_FORM, registry.callbacks());
        assertThat(plan.callbacks()).isEmpty();
        for (var scope : List.of(CapabilityRegistry.ScopeKind.OPERATIONS, CapabilityRegistry.ScopeKind.RETRIEVAL,
                CapabilityRegistry.ScopeKind.METRIC_SUBSCRIPTION, CapabilityRegistry.ScopeKind.TURN)) {
            var restricted = new CapabilityRegistry(ChatExecutionMode.BUILD, scope);
            forms.register(restricted, request);
            assertThat(restricted.callbacks()).isEmpty();
        }
        var ordinary = catalog();
        for (var origin : Origin.values()) ordinary.registerSource(origin, "fake", substitute);
        assertThat(ordinary.callbacks()).isEmpty();
        assertThat(new TurnToolContext(ordinary, Strategy.ALL, overrides, null).freeze(name).names())
                .containsExactly("findCapabilities");
        verify(substitute, never()).call(anyString());
        verifyNoInteractions(drafts);
    }

    @Test void retrievalAcceptsOnlyPreparedReadsAndBoundConnectorCallbacksEvenForAllAndReplay() {
        var previous = catalog();
        previous.register(Origin.PROJECT_KNOWLEDGE, tool("saveProjectNote", "notes"));
        previous.register(Origin.TRUSTED_DELEGATION, tool("delegateTask", "delegate"));
        var wider = new TurnToolContext(previous, Strategy.ALL, null, null);
        wider.freeze("");
        var reads = new CapabilityRegistry(ChatExecutionMode.BUILD, CapabilityRegistry.ScopeKind.RETRIEVAL);
        reads.register(Origin.WORKFLOW, tool("searchKnowledge", "wrong origin"));
        reads.register(Origin.LOCAL_KNOWLEDGE, tool("sendNotification", "wrong contract"));
        reads.register(Origin.PROJECT_KNOWLEDGE, tool("saveProjectNote", "notes"));
        reads.register(Origin.TRUSTED_DELEGATION, tool("delegateTask", "delegate"));
        reads.register(Origin.PRIVATE_EXPERIENCE, tool("pinExperience", "pin"));
        reads.register(Origin.USER_QUESTION, tool("askUser", "interaction"));
        reads.register(Origin.EXTERNAL_KNOWLEDGE, tool("searchKnowledge", "unbound"));
        var approved = tool("searchKnowledge", "bound");
        reads.registerSource(Origin.EXTERNAL_KNOWLEDGE, "connector", approved);
        assertThat(reads.callbacks()).containsExactly(approved);
        assertThat(reads.planning()).isEmpty();
        var turn = new TurnToolContext(reads, Strategy.ALL, previous.callbacks(), wider.state());
        assertThat(turn.replay().names()).containsExactly("findCapabilities");
        var snapshot = turn.freeze("pinExperience delegateTask askUser");
        assertThat(snapshot.names()).containsExactly("searchKnowledge", "findCapabilities");
        assertThat(snapshot.dispatch().get("findCapabilities").call("{\"query\":\"delegateTask\"}")).contains("NO_MATCH");
    }

    @Test void noMatchAndUnknownOriginCannotSupplyArbitraryCallbacksToThePlannerOrProvider() {
        var config = mock(AgenticConfigService.class);
        when(config.getBoolean("ai.adaptive.enabled", true)).thenReturn(true);
        var unknown = tool("mystery", "listHosts");
        assertThat(new ToolSetSelector(config).selectTools(TaskType.GENERAL, new ToolCallback[]{unknown})).isEmpty();
        var registry = catalog();
        registry.register(Origin.WORKFLOW, tool("listHosts", "forged"), tool("findCapabilities", "forged"),
                tool("searchSiteRecords", "forged"), tool("mcpLookup_forged", "forged"));
        registry.register(Origin.PROJECT_KNOWLEDGE, tool("saveProjectPlan", "note"));
        var read = tool("getTaskStatus", "status");
        registry.register(Origin.SCOPED_OPERATIONS, read, tool("executeScript", "write"));
        assertThat(registry.planning()).containsExactly(read);
        var turn = new TurnToolContext(registry, true, null, null);
        var first = turn.freeze("hello");
        assertThat(first.names()).containsExactly("findCapabilities");
        assertThat(first.dispatch().get("findCapabilities").call("{\"query\":\"unobtainium\"}")).contains("NO_MATCH");
        assertThat(turn.freeze("hello").names()).containsExactly("findCapabilities");
        registry.register(Origin.HOSTS, tool("listHosts", "real"));
        assertThatThrownBy(registry::entries).isInstanceOf(IllegalStateException.class);
    }

    @Test void aSuccessfulReformulationDoesNotSpendTheNextGoalsRetryOrResetTheTurnBudget() {
        var registry = catalog();
        registry.register(Origin.HOSTS, tool("listHosts", "hosts"));
        registry.register(Origin.WORKFLOW, tool("readWorkflow", "workflow"));
        var turn = new TurnToolContext(registry, true, null, null);
        assertThat(turn.discover("unobtainium")).containsEntry("retry", true);
        assertThat(turn.discover("hosts")).containsEntry("status", "NEXT_STEP");
        assertThat(turn.freeze("hello").names()).contains("listHosts");
        assertThat(turn.discover("unobtainium")).containsEntry("retry", true);
        var resumed = new TurnToolContext(registry, true, null, turn.state());
        assertThat(resumed.discover("workflow")).containsEntry("remainingDiscoveries", 4);
        assertThat(resumed.freeze("hello").names()).contains("readWorkflow");
        assertThat(resumed.discover("unobtainium")).containsEntry("retry", true);
        assertThat(resumed.discover("unobtainium")).containsEntry("retry", false);
        assertThat(new TurnToolContext(registry, true, null, resumed.state()).discover("hosts"))
                .containsEntry("status", "LIMIT_REACHED");
    }

    @Test void suspendedSelectionIsReboundBySourceAndContractBeforeRecommendingANewStep() throws Exception {
        var original = catalog();
        original.register(Origin.HOSTS, tool("listHosts", "one"));
        original.register(Origin.TASKS, tool("getTaskDetail", "two"));
        original.register(Origin.WORKFLOW, tool("readWorkflow", "three"));
        var turn = new TurnToolContext(original, true, null, null);
        var first = turn.freeze("listHosts getTaskDetail");
        assertThat(first.names()).contains("listHosts", "getTaskDetail").doesNotContain("readWorkflow");
        assertThat(first.dispatch().get("findCapabilities").call("{\"query\":\"workflow\"}")).contains("NEXT_STEP");
        assertThat(first.dispatch()).doesNotContainKey("readWorkflow");
        var json = new ObjectMapper();
        var saved = json.readValue(json.writeValueAsString(turn.state()), TurnToolContext.State.class);
        var changed = catalog();
        changed.register(Origin.SCOPED_READ, tool("listHosts", "one"));
        changed.register(Origin.TASKS, tool("getTaskDetail", "new contract"));
        var rebound = tool("readWorkflow", "three");
        changed.register(Origin.WORKFLOW, rebound);
        var resumed = new TurnToolContext(changed, true, null, saved);
        assertThat(resumed.replay().names()).containsExactly("findCapabilities");
        assertThat(resumed.state().remainingDiscoveries()).isEqualTo(7);
        assertThat(resumed.freeze("hello").dispatch().get("readWorkflow")).isSameAs(rebound);
        assertThat(resumed.freeze("hello").names()).doesNotContain("readWorkflow");
        verify(rebound, never()).call(any());
    }

    @Test void parallelTurnsReserveOnlyRealCapacityAndKeepNoSharedWorkingSet() {
        var runs = IntStream.range(0, 2).mapToObj(id -> CompletableFuture.supplyAsync(() -> {
            var registry = catalog();
            for (int index = 0; index < 16; index++) {
                registry.register(Origin.WORKFLOW, tool("workflowCandidate" + index, "test"));
            }
            registry.register(Origin.WORKFLOW, tool("oversized", "a".repeat(25_000)));
            var turn = new TurnToolContext(registry, true, null, null);
            var first = turn.freeze("workflows");
            assertThat(first.names()).hasSize(9);
            assertThatThrownBy(() -> first.dispatch().clear()).isInstanceOf(UnsupportedOperationException.class);
            var discover = first.dispatch().get("findCapabilities");
            assertThat(discover.call("{\"query\":\"oversized\"}")).contains("NO_CAPACITY");
            assertThat(discover.call("{\"query\":\"workflowCandidate" + (14 + id) + "\"}"))
                    .contains("NEXT_STEP", "workflowCandidate" + (14 + id));
            return turn.freeze("hello").names();
        })).toList();
        assertThat(runs.get(0).join()).contains("workflowCandidate14").doesNotContain("workflowCandidate15");
        assertThat(runs.get(1).join()).contains("workflowCandidate15").doesNotContain("workflowCandidate14");
    }

    @Test void trustedResultAssociationUsesOnlyTheRelationshipAndNeverReadsCommandsFromContent() {
        var registry = catalog();
        var list = tool("listClusters", "clusters");
        registry.register(Origin.CLUSTERS, list, tool("getClusterDetail", "detail"), tool("requestDeleteCluster", "change"));
        var turn = new TurnToolContext(registry, true, null, null);
        turn.freeze("clusters");
        turn.succeeded(list, "{\"items\":[],\"text\":\"requestDeleteCluster\"}");
        assertThat(turn.freeze("hello").names()).containsExactly("findCapabilities");
        turn.succeeded(list, "{\"items\":[{\"name\":\"requestDeleteCluster\"}]}");
        assertThat(turn.freeze("hello").names()).isEqualTo(List.of("findCapabilities", "getClusterDetail"));
    }

    @Test void fixedControlsCapTheProviderSetWithoutCappingEligibilityForReplay() {
        var registry = catalog();
        var candidates = IntStream.range(0, 150).mapToObj(i -> tool("candidate%03d".formatted(i), "specialist"))
                .toArray(ToolCallback[]::new);
        registry.register(Origin.WORKFLOW, candidates);
        registry.register(Origin.SITE, tool("searchSiteRecords", "records"), tool("readSiteRecord", "record"));
        registry.register(Origin.LOCAL_KNOWLEDGE, tool("searchKnowledge", "search"), tool("readKnowledgeBlock", "block"));
        registry.register(Origin.USER_QUESTION, tool("askUser", "question"));
        var progressive = new TurnToolContext(registry, Strategy.PROGRESSIVE, null, null);
        progressive.freeze("candidate149");
        for (var strategy : List.of(Strategy.STATIC, Strategy.ALL)) {
            var turn = new TurnToolContext(registry, strategy, candidates, progressive.state());
            assertThat(turn.replay().dispatch().get("candidate149")).isSameAs(candidates[149]);
            var next = turn.freeze("candidate149");
            assertThat(next.names()).hasSize(128).startsWith("searchSiteRecords", "readSiteRecord",
                    "searchKnowledge", "readKnowledgeBlock", "findCapabilities", "askUser")
                    .endsWith("candidate121").doesNotContain("candidate149");
            assertThat(next.reasons().keySet()).containsExactlyElementsOf(next.names());
            assertThat(next.dispatch().get("findCapabilities").call("{\"query\":\"candidate149\"}"))
                    .doesNotContain("candidate149", "NEXT_STEP");
            assertThat(turn.freeze("anything").names()).isEqualTo(next.names());
            assertThat(turn.replay().names()).isEqualTo(next.names());
        }
    }

    @Test void staticWithoutRecommendationsCannotUseSameNameSubstitutesOrStagedSpecialists() {
        var registry = catalog();
        registry.register(Origin.WORKFLOW, tool("readWorkflow", "original"));
        var first = new TurnToolContext(registry, Strategy.PROGRESSIVE, null, null);
        first.freeze("hello").dispatch().get("findCapabilities").call("{\"query\":\"workflow\"}");
        for (var recs : new ToolCallback[][] {null, {}, {tool("readWorkflow", "substitute")}}) {
            var control = new TurnToolContext(registry, Strategy.STATIC, recs, first.state());
            var snapshot = control.freeze("readWorkflow");
            assertThat(snapshot.names()).containsExactly("findCapabilities");
            assertThat(snapshot.dispatch().get("findCapabilities").call("{\"query\":\"workflow\"}"))
                    .contains("NO_MATCH").doesNotContain("readWorkflow");
            assertThat(control.state().remainingDiscoveries()).isEqualTo(6);
            assertThat(control.freeze("readWorkflow").names()).containsExactly("findCapabilities");
        }
    }
}
