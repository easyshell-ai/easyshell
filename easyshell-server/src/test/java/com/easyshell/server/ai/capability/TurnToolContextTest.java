package com.easyshell.server.ai.capability;

import com.easyshell.server.ai.action.BusinessDrafts;
import com.easyshell.server.ai.action.BusinessFormTools;
import com.easyshell.server.ai.action.FormalInvestigation;
import com.easyshell.server.ai.capability.CapabilityRegistry.Identity;
import com.easyshell.server.ai.capability.SessionToolBindings.Selection;
import com.easyshell.server.ai.context.ChatExecutionMode;
import com.easyshell.server.ai.context.PlanToolPolicy.Origin;
import com.easyshell.server.ai.extension.McpChatTools;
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

    private static List<Identity> identities(CapabilityRegistry registry) {
        return registry.entries().stream().map(CapabilityRegistry.Entry::identity).toList();
    }

    @Test void durableTurnsInitializeCoreOnceAndRequireExplicitMcpBinding() {
        var registry = catalog();
        registry.register(Origin.HOSTS, tool("listHosts", "hosts"));
        var initial = new Selection(1, identities(registry));
        var lookup = mock(McpChatTools.Lookup.class);
        String name = "mcpLookup_" + "a".repeat(40);
        when(lookup.getToolDefinition()).thenReturn(ToolDefinition.builder().name(name)
                .description("reviewed lookup").inputSchema("{\"type\":\"object\"}").build());
        registry.register(Origin.MCP, lookup);
        assertThat(identities(registry)).isEqualTo(initial.tools());
        when(lookup.connectionId()).thenReturn("source-id");
        when(lookup.selected()).thenReturn(true);
        registry.register(Origin.MCP, lookup);
        var empty = new Selection(2, List.of());
        var explicit = new Selection(3, List.of(identities(registry).get(1)));
        var store = mock(SessionToolBindings.class);
        when(store.open("chat", initial.tools())).thenReturn(initial, empty, explicit);
        when(store.replace("chat", 1, List.of())).thenReturn(empty);
        when(store.replace("chat", 2, explicit.tools())).thenReturn(explicit);

        var first = new TurnToolContext(registry, true, null, store, "chat");
        var offered = first.freeze();
        assertThat(offered.names()).containsExactly("listHosts", "toolCatalog", "manageTools");
        assertThat(first.manage("unbind", List.of("listHosts"))).containsEntry("revision", 2L);
        assertThat(offered.names()).contains("listHosts");
        assertThat(offered.bindingRevision()).isEqualTo(1L);
        assertThat(first.freeze().bindingRevision()).isEqualTo(2L);
        var narrowed = first.narrow(offered, true, false);
        assertThat(narrowed.bindingRevision()).isEqualTo(1L);
        assertThat(narrowed.names()).doesNotContain("listHosts");

        var second = new TurnToolContext(registry, true, null, store, "chat");
        assertThat(second.freeze().names()).containsExactly("toolCatalog", "manageTools");
        assertThat(second.catalog()).containsEntry("revision", 2L);
        assertThat(second.manage("unbind", List.of("manageTools"))).containsEntry("status", "INVALID_OPERATION");
        assertThat(second.manage("bind", List.of(name))).containsEntry("status", "NEXT_STEP").containsEntry("revision", 3L);
        var third = new TurnToolContext(registry, true, null, store, "chat");
        assertThat(third.freeze().dispatch()).containsEntry(name, lookup).doesNotContainKey("listHosts");
        assertThat(third.freeze().connectionId(name)).isEqualTo("source-id");
        verify(lookup, never()).call(anyString());
    }

    @Test void unrelatedChangesRetainUnavailableIdentitiesWithoutBindingNamesakes() {
        var original = catalog();
        original.register(Origin.HOSTS, tool("listHosts", "hosts"));
        original.register(Origin.TASKS, tool("getTaskDetail", "original"));
        original.registerSource(Origin.LOCAL_KNOWLEDGE, "first", tool("searchKnowledge", "search"));
        original.register(Origin.CLUSTERS, tool("listClusters", "clusters"));
        var stored = new Selection(4, identities(original));
        var changed = catalog();
        changed.register(Origin.SCOPED_READ, tool("listHosts", "hosts"));
        changed.register(Origin.TASKS, tool("getTaskDetail", "changed"));
        changed.registerSource(Origin.LOCAL_KNOWLEDGE, "second", tool("searchKnowledge", "search"));
        var workflow = tool("readWorkflow", "workflow");
        changed.register(Origin.WORKFLOW, workflow);
        original.register(Origin.WORKFLOW, workflow);
        var updated = new Selection(5, identities(original));
        var store = mock(SessionToolBindings.class);
        when(store.open(eq("chat"), anyList())).thenReturn(stored, updated);
        when(store.replace("chat", 4, updated.tools())).thenReturn(updated);

        var turn = new TurnToolContext(changed, true, null, store, "chat");
        assertThat(turn.freeze().names()).containsExactly("toolCatalog", "manageTools");
        var items = new ObjectMapper().valueToTree(turn.catalog()).path("tools");
        assertThat(items).extracting(item -> item.path("id").asText()).doesNotContain("listClusters");
        assertThat(items).filteredOn(item -> item.path("bound").asBoolean())
                .extracting(item -> item.path("id").asText()).containsExactly("toolCatalog", "manageTools");
        assertThat(turn.manage("bind", List.of("readWorkflow", "searchKnowledge"))).containsEntry("status", "UNAVAILABLE");
        var receipt = turn.manage("bind", List.of("readWorkflow"));
        assertThat(receipt).containsEntry("revision", 5L)
                .containsEntry("tools", List.of("readWorkflow", "toolCatalog", "manageTools"));
        var restored = new TurnToolContext(original, true, null, store, "chat");
        assertThat(restored.freeze().names())
                .contains("listHosts", "getTaskDetail", "searchKnowledge", "listClusters", "readWorkflow");
    }

    @Test void suspendedBatchReplaysOnlyExactCurrentCallbacksWhileNextOfferUsesTheSession() {
        var prior = catalog();
        prior.register(Origin.HOSTS, tool("listHosts", "hosts"));
        prior.register(Origin.TASKS, tool("getTaskDetail", "original"));
        prior.register(Origin.CLUSTERS, tool("listClusters", "revoked"));
        prior.register(Origin.WORKFLOW, tool("readWorkflow", "workflow"));
        var suspended = new TurnToolContext(prior, true, null);
        assertThat(suspended.freeze().bindingRevision()).isNull();
        suspended.manage("bind", List.of("readWorkflow"));

        var current = catalog();
        var newlyBound = tool("getTaskStatus", "status");
        current.register(Origin.SCOPED_OPERATIONS, newlyBound);
        var latest = new Selection(9, identities(current));
        var fresh = tool("listHosts", "hosts");
        current.register(Origin.HOSTS, fresh);
        current.register(Origin.TASKS, tool("getTaskDetail", "changed"));
        current.register(Origin.WORKFLOW, tool("readWorkflow", "workflow"));
        var store = mock(SessionToolBindings.class);
        when(store.open(eq("chat"), anyList())).thenReturn(latest);

        var resumed = new TurnToolContext(current, true, suspended.state(), store, "chat");
        var replay = resumed.replay();
        assertThat(replay.bindingRevision()).isNull();
        assertThat(replay.names()).containsExactly("listHosts", "toolCatalog", "manageTools");
        assertThat(replay.dispatch().get("listHosts")).isSameAs(fresh);
        var next = resumed.freeze();
        assertThat(next.bindingRevision()).isEqualTo(9L);
        assertThat(resumed.state().staged()).isEmpty();
        assertThat(resumed.state().batch()).isEqualTo(next.identities());
        assertThat(next.names()).containsExactly("getTaskStatus", "toolCatalog", "manageTools");
        assertThat(next.dispatch().get("getTaskStatus")).isSameAs(newlyBound);
        verify(store, never()).replace(anyString(), anyLong(), anyList());
    }

    @Test void incidentReviewUsesTheReadSnapshotWithoutOpeningOrInitializingTheSession() {
        var store = mock(SessionToolBindings.class);
        var operations = new CapabilityRegistry(ChatExecutionMode.BUILD, CapabilityRegistry.ScopeKind.OPERATIONS, true);
        var incident = tool("readOpsIncident", "incident");
        operations.register(Origin.OPERATIONS, incident, tool("readOpsRuleSample", "previous"), tool("createOpsRule", "write"));
        var review = CapabilityRegistry.incidentReview(new Selection(7, identities(operations)));
        review.register(Origin.OPERATIONS, incident, tool("readOpsRuleSample", "changed"), tool("createOpsRule", "write"));
        var turn = new TurnToolContext(review, true, null, store, "chat");
        assertThat(turn.freeze().bindingRevision()).isEqualTo(7L);
        assertThat(turn.freeze().names()).containsExactly("readOpsIncident", "toolCatalog", "manageTools");
        assertThat(turn.catalog()).containsEntry("revision", 7L);
        assertThat(CapabilityRegistry.incidentReview(null).interactive()).isFalse();
        verifyNoInteractions(store);
    }

    @Test void staleUnbindOfALocallyAbsentToolReturnsTheCurrentEligibleSelection() {
        var registry = catalog();
        registry.register(Origin.WORKFLOW, tool("readWorkflow", "workflow"));
        var other = catalog();
        other.register(Origin.CLUSTERS, tool("listClusters", "hidden"));
        var hidden = identities(other);
        other.register(Origin.WORKFLOW, tool("readWorkflow", "workflow"));
        var concurrent = new Selection(3, identities(other));
        var store = mock(SessionToolBindings.class);
        when(store.open("chat", List.of())).thenReturn(new Selection(2, List.of()));
        when(store.replace("chat", 2, List.of())).thenReturn(concurrent);
        when(store.replace("chat", 3, hidden)).thenReturn(new Selection(4, hidden));
        when(store.replace("chat", 4, hidden)).thenReturn(new Selection(4, hidden));

        var turn = new TurnToolContext(registry, true, null, store, "chat");
        var batch = turn.freeze();
        assertThat(turn.manage("unbind", List.of("readWorkflow")))
                .containsEntry("status", "CONFLICT").containsEntry("revision", 3L)
                .containsEntry("tools", List.of("readWorkflow", "toolCatalog", "manageTools"));
        assertThat(batch.dispatch()).doesNotContainKey("readWorkflow");
        assertThat(turn.freeze().names()).contains("readWorkflow").doesNotContain("listClusters");
        assertThat(turn.manage("unbind", List.of("readWorkflow")))
                .containsEntry("status", "NEXT_STEP").containsEntry("revision", 4L);
        assertThat(turn.freeze().names()).containsExactly("toolCatalog", "manageTools");
        assertThat(turn.manage("unbind", List.of("readWorkflow")))
                .containsEntry("status", "NEXT_STEP").containsEntry("revision", 4L);
    }

    @Test void concurrentWriteAtTheExpectedNextRevisionCannotMasqueradeAsOurUnbind() {
        var registry = catalog();
        registry.register(Origin.HOSTS, tool("listHosts", "hosts"));
        var initial = new Selection(1, identities(registry));
        registry.register(Origin.WORKFLOW, tool("readWorkflow", "workflow"));
        var concurrent = new Selection(2, identities(registry));
        var store = mock(SessionToolBindings.class);
        when(store.open("chat", initial.tools())).thenReturn(initial);
        when(store.replace("chat", 1, List.of())).thenReturn(concurrent);

        var turn = new TurnToolContext(registry, true, null, store, "chat");
        var batch = turn.freeze();
        assertThat(turn.manage("unbind", List.of("listHosts")))
                .containsEntry("status", "CONFLICT").containsEntry("revision", 2L)
                .containsEntry("tools", List.of("listHosts", "readWorkflow", "toolCatalog", "manageTools"));
        assertThat(batch.names()).contains("listHosts").doesNotContain("readWorkflow");
        assertThat(turn.freeze().names()).contains("listHosts", "readWorkflow");
        verify(store, times(1)).replace(anyString(), anyLong(), anyList());
    }

    @Test void failedStoreOperationsNeverPublishUncommittedBindingsOrFallBackToDefaults() {
        var registry = catalog();
        registry.register(Origin.HOSTS, tool("listHosts", "hosts"));
        var store = mock(SessionToolBindings.class);
        when(store.open("chat", identities(registry))).thenReturn(new Selection(7, List.of()))
                .thenThrow(new IllegalStateException("open failed"));
        var turn = new TurnToolContext(registry, true, null, store, "chat");
        when(store.replace("chat", 7, identities(registry))).thenAnswer(invocation -> {
            assertThat(turn.freeze().names()).doesNotContain("listHosts");
            throw new IllegalStateException("commit failed");
        });
        assertThatIllegalStateException().isThrownBy(() -> turn.manage("bind", List.of("listHosts")));
        assertThat(turn.freeze().names()).doesNotContain("listHosts");
        assertThat(turn.catalog()).containsEntry("revision", 7L);
        assertThatIllegalStateException().isThrownBy(() -> new TurnToolContext(registry, true, null, store, "chat"));
    }

    @Test void aNamesakeCannotReplaceARegisteredFormOrInjectOneFromAnotherOrigin() {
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
        when(proofs.offerDraft(request)).thenReturn(new HumanTurnProof.Proof(1, "chat", "turn", "run", "digest", 1, "Security"));
        var drafts = mock(BusinessDrafts.class);
        var forms = new BusinessFormTools(proofs, drafts, List.of(new FormalInvestigation(), new ChatOpsPlan()));
        var registry = catalog();
        forms.register(registry, request);
        registry.register(Origin.BUSINESS_FORM, substitute);
        assertThat(registry.callbacks()).hasSize(3).doesNotContain(substitute);
        assertThat(registry.entries()).allSatisfy(entry -> {
            assertThat(entry.origin()).isEqualTo(Origin.BUSINESS_FORM);
            assertThat(entry.identity().effect()).isEqualTo(CapabilityRegistry.Effect.PREPARE);
            assertThat(entry.identity().scopeKind()).isEqualTo(CapabilityRegistry.ScopeKind.TURN);
        });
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
        verify(substitute, never()).call(anyString());
        verifyNoInteractions(drafts);
    }

    @Test void retrievalAcceptsOnlyPreparedReadsAndBoundConnectorCallbacksEvenForAllAndReplay() {
        var previous = catalog();
        previous.register(Origin.PROJECT_KNOWLEDGE, tool("saveProjectNote", "notes"));
        previous.register(Origin.TRUSTED_DELEGATION, tool("delegateTask", "delegate"));
        var wider = new TurnToolContext(previous, true, null);
        wider.freeze();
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
        var turn = new TurnToolContext(reads, true, wider.state());
        assertThat(turn.replay().names()).containsExactly("toolCatalog", "manageTools");
        var snapshot = turn.freeze();
        assertThat(snapshot.names()).containsExactly("searchKnowledge", "toolCatalog", "manageTools");
        assertThat(snapshot.dispatch().get("searchKnowledge")).isSameAs(approved);
        assertThat(snapshot.dispatch().get("manageTools").call("{\"operation\":\"bind\",\"ids\":[\"delegateTask\"]}")).contains("UNAVAILABLE");
    }

    @Test void unavailableNamesCannotSupplyArbitraryCallbacks() {
        var incident = new CapabilityRegistry(ChatExecutionMode.BUILD, CapabilityRegistry.ScopeKind.OPERATIONS);
        incident.register(Origin.OPERATIONS, tool("executeScript", "unscoped"));
        assertThat(incident.callbacks()).isEmpty();
        var registry = catalog();
        var forged = tool("listHosts", "forged");
        registry.register(Origin.WORKFLOW, forged, tool("findCapabilities", "forged"),
                tool("searchSiteRecords", "forged"), tool("mcpLookup_forged", "forged"));
        registry.register(Origin.PROJECT_KNOWLEDGE, tool("saveProjectPlan", "note"));
        var read = tool("getTaskStatus", "status");
        registry.register(Origin.SCOPED_OPERATIONS, read, tool("executeScript", "write"));
        var turn = new TurnToolContext(registry, true, null);
        var first = turn.freeze();
        assertThat(registry.callbacks()).doesNotContain(forged);
        assertThat(first.callbacks()).doesNotContain(forged);
        assertThat(first.dispatch()).doesNotContainKey("listHosts");
        assertThat(turn.manage("bind", List.of("listHosts"))).containsEntry("status", "UNAVAILABLE");
        verify(forged, never()).call(anyString());
        assertThat(first.names()).contains("toolCatalog", "manageTools").doesNotContain("getTaskStatus", "findCapabilities", "searchSiteRecords", "mcpLookup_forged");
        assertThat(first.dispatch().get("manageTools").call("{\"operation\":\"bind\",\"ids\":[\"unobtainium\"]}")).contains("UNAVAILABLE");
        assertThat(turn.freeze().names()).isEqualTo(first.names());
        registry.register(Origin.HOSTS, tool("listHosts", "real"));
        assertThat(registry.entries()).extracting(CapabilityRegistry.Entry::name).containsOnlyOnce("listHosts");
        registry.register(Origin.SCOPED_READ, tool("listHosts", "duplicate"));
        assertThatThrownBy(registry::entries).isInstanceOf(IllegalStateException.class);
    }

    @Test void restoredSelectionRejectsChangedSourcesAndContracts() throws Exception {
        var original = catalog();
        original.register(Origin.HOSTS, tool("listHosts", "one"));
        original.register(Origin.TASKS, tool("getTaskDetail", "two"));
        original.register(Origin.WORKFLOW, tool("readWorkflow", "three"));
        var turn = new TurnToolContext(original, true, null);
        var first = turn.freeze();
        assertThat(first.names()).contains("listHosts", "getTaskDetail").doesNotContain("readWorkflow");
        assertThat(first.dispatch().get("manageTools").call("{\"operation\":\"bind\",\"ids\":[\"readWorkflow\"]}")).contains("NEXT_STEP");
        assertThat(first.dispatch()).doesNotContainKey("readWorkflow");
        var json = new ObjectMapper();
        var saved = json.readValue(json.writeValueAsString(turn.state()), TurnToolContext.State.class);
        var changed = catalog();
        changed.register(Origin.SCOPED_READ, tool("listHosts", "one"));
        changed.register(Origin.TASKS, tool("getTaskDetail", "new contract"));
        var rebound = tool("readWorkflow", "three");
        changed.register(Origin.WORKFLOW, rebound);
        var resumed = new TurnToolContext(changed, true, saved);
        assertThat(resumed.replay().names()).containsExactly("toolCatalog", "manageTools");
        var eligible = resumed.freeze().dispatch();
        assertThat(eligible).containsEntry("readWorkflow", rebound).containsKeys("listHosts", "getTaskDetail");
        verify(rebound, never()).call(any());
    }

    @Test void explicitBindingAndReplayRequireTheSameSourceAndDefinition() throws Exception {
        var original = catalog();
        original.registerSource(Origin.WORKFLOW, "source", tool("readWorkflow", "contract"));
        var turn = new TurnToolContext(original, true, null);
        assertThat(turn.manage("bind", List.of("readWorkflow"))).containsEntry("status", "NEXT_STEP");
        assertThat(turn.freeze().dispatch()).containsKey("readWorkflow");
        var json = new ObjectMapper();
        var saved = json.readValue(json.writeValueAsString(turn.state()), TurnToolContext.State.class);
        for (String change : List.of("source", "definition", "none")) {
            var current = catalog();
            var replacement = tool("readWorkflow", change.equals("definition") ? "new" : "contract");
            current.registerSource(Origin.WORKFLOW, change.equals("source") ? "other" : "source", replacement);
            var restored = new TurnToolContext(current, true, saved);
            for (var step : List.of(restored.replay(), restored.freeze())) {
                if (change.equals("none")) assertThat(step.dispatch().get("readWorkflow")).isSameAs(replacement);
                else {
                    assertThat(step.dispatch()).doesNotContainKey("readWorkflow");
                    assertThat(step.callbacks()).doesNotContain(replacement);
                }
            }
            verify(replacement, never()).call(anyString());
        }
    }

    @Test void interleavedRequestsCannotExchangeCallbacksOrChangeAnExistingBatch() {
        var first = tool("readWorkflow", "workflow");
        var second = tool("readWorkflow", "workflow");
        var turns = List.of(first, second).stream().map(callback -> {
            var registry = catalog();
            registry.register(Origin.WORKFLOW, callback);
            return new TurnToolContext(registry, true, null);
        }).toList();
        var a = turns.get(0).freeze();
        var b = turns.get(1).freeze();
        a.dispatch().get("manageTools").call("{\"operation\":\"bind\",\"ids\":[\"readWorkflow\"]}");
        assertThat(turns.get(1).freeze().dispatch()).doesNotContainKey("readWorkflow");
        b.dispatch().get("manageTools").call("{\"operation\":\"bind\",\"ids\":[\"readWorkflow\"]}");
        assertThat(a.dispatch()).doesNotContainKey("readWorkflow");
        assertThat(b.dispatch()).doesNotContainKey("readWorkflow");
        assertThat(turns.get(0).freeze().dispatch().get("readWorkflow")).isSameAs(first);
        assertThat(turns.get(1).freeze().dispatch().get("readWorkflow")).isSameAs(second);
    }

    @Test void bindingIsExplicitAtomicAndSurvivesUnrelatedCallsUntilUnbound() {
        var registry = catalog();
        var read = tool("readWorkflow", "workflow");
        registry.register(Origin.WORKFLOW, read);
        var turn = new TurnToolContext(registry, true, null);
        var first = turn.freeze();
        var manage = first.dispatch().get("manageTools");
        assertThat(first.dispatch().get("toolCatalog").call("{}")).contains("readWorkflow");
        assertThat(manage.call("{\"operation\":\"bind\",\"ids\":[\"readWorkflow\",\"missing\"]}"))
                .contains("UNAVAILABLE");
        assertThat(turn.freeze().dispatch()).doesNotContainKey("readWorkflow");
        assertThat(manage.call("{\"operation\":\"bind\",\"ids\":[\"readWorkflow\"]}")).contains("NEXT_STEP");
        assertThat(first.dispatch()).doesNotContainKey("readWorkflow");
        var frozen = turn.freeze();
        assertThat(turn.freeze().dispatch()).containsEntry("readWorkflow", read);
        assertThat(manage.call("{\"operation\":\"unbind\",\"ids\":[\"readWorkflow\"]}")).contains("NEXT_STEP");
        assertThat(turn.freeze().dispatch()).doesNotContainKey("readWorkflow");
        assertThat(frozen.dispatch()).containsEntry("readWorkflow", read);
        verify(read, never()).call(anyString());
    }
}
