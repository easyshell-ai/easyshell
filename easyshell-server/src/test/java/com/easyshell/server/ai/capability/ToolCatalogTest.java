package com.easyshell.server.ai.capability;

import com.easyshell.server.ai.capability.CapabilityRegistry.Entry;
import com.easyshell.server.ai.capability.CapabilityRegistry.ScopeKind;
import com.easyshell.server.ai.capability.SessionToolBindings.Selection;
import com.easyshell.server.ai.context.ChatExecutionMode;
import com.easyshell.server.ai.context.PlanToolPolicy.Origin;
import com.easyshell.server.ai.extension.ExtensionService;
import com.easyshell.server.ai.extension.McpChatTools;
import com.easyshell.server.ai.extension.SkillChatTool;
import com.easyshell.server.ai.extension.skill.SkillScriptTools;
import com.easyshell.server.ai.service.AiChatQuestionService;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class ToolCatalogTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    private static ToolCallback tool(String id) {
        var tool = mock(ToolCallback.class);
        when(tool.getToolDefinition()).thenReturn(ToolDefinition.builder().name(id)
                .description("Test callback").inputSchema("{\"type\":\"object\"}").build());
        return tool;
    }

    private static JsonNode page(ToolSnapshot snapshot, String input) throws Exception {
        return JSON.readTree(snapshot.dispatch().get("toolCatalog").call(input));
    }

    private static List<String> ids(JsonNode items) {
        var result = new ArrayList<String>();
        for (var item : items) result.add(item.required("id").textValue());
        return result;
    }

    @Test void onlyTrustedGlobalBuildScriptsWithDurableBindingsSurviveAndWithdrawalRemovesDiscovery() {
        String name = SkillScriptTools.NAME;
        var script = mock(SkillScriptTools.Run.class);
        var forged = tool(name);
        var definition = forged.getToolDefinition();
        when(script.getToolDefinition()).thenReturn(definition);
        when(script.catalogRevision()).thenReturn("frozen-catalog");
        for (var scope : ScopeKind.values()) {
            for (var mode : ChatExecutionMode.values()) {
                var registry = new CapabilityRegistry(mode, scope, true);
                for (var origin : Origin.values()) registry.register(origin, forged);
                registry.register(Origin.SHELL, script);
                registry.registerSource(Origin.SKILL_SCRIPT, "substitute", script);
                assertThat(registry.entries()).isEmpty();
                registry.register(Origin.SKILL_SCRIPT, script);
                if (scope != ScopeKind.GLOBAL || mode != ChatExecutionMode.BUILD) {
                    assertThat(registry.entries()).isEmpty();
                    continue;
                }
                var identity = registry.entries().get(0).identity();
                assertThat(identity.revision()).isEqualTo("frozen-catalog");
                assertThat(identity.effect()).isEqualTo(CapabilityRegistry.Effect.DISPATCH);
                assertThat(new TurnToolContext(registry, false, null).names()).doesNotContain(name);
                var store = mock(SessionToolBindings.class);
                assertThatThrownBy(() -> TurnToolContext.initializeChild(registry, store, "child", null,
                        List.of(name), List.of())).isInstanceOf(com.easyshell.server.ai.security.ChatAdmissionRejection.class);
                verifyNoInteractions(store);
                when(store.open(eq("primary"), anyList())).thenReturn(new Selection(3, List.of(identity)));
                var tools = new TurnToolContext(registry, true, null, store, "primary");
                var snapshot = tools.freeze();
                assertThat(snapshot.names()).contains(name);
                assertThat(tools.narrow(snapshot, false, false).names()).doesNotContain(name);
                assertThat(tools.manage("bind", List.of(name))).containsEntry("status", "UNAVAILABLE");
                verify(store, never()).replace(any(), anyLong(), any());
            }
        }
    }

    @ParameterizedTest @EnumSource(ChatExecutionMode.class)
    void filtersIntersectWithinTheActualScopeAndBuildContractsRemainDiscoverable(ChatExecutionMode mode) throws Exception {
        var registry = new CapabilityRegistry(mode, ScopeKind.BOUND, true);
        var execute = tool("executeScript");
        registry.register(Origin.SCOPED_OPERATIONS, tool("getTaskOutput"), execute, tool("getTaskStatus"));
        registry.register(Origin.SCOPED_READ, tool("listHosts"));
        registry.register(Origin.WORKFLOW, tool("unreviewedMethod"));
        var turn = new TurnToolContext(registry, true, null);
        var snapshot = turn.freeze();
        var root = page(snapshot, "{}");
        assertThat(ids(root.required("modules"))).containsExactly("session", "hosts", "execution");
        assertThat(ids(root.required("tools"))).contains("toolCatalog", "manageTools", "executeScript")
                .doesNotContain("unreviewedMethod", "getTaskDetail");
        var module = page(snapshot, "{\"module\":\"execution\",\"limit\":1}");
        var groups = module.at("/modules/0/groups");
        assertThat(ids(groups)).containsExactly("execution.scripts");
        assertThat(groups.at("/0/count").intValue()).isEqualTo(3);
        var item = module.at("/tools/0");
        assertThat(item.required("id").asText()).isEqualTo("executeScript");
        assertThat(item.required("group").asText()).isEqualTo("execution.scripts");
        assertThat(item.required("minimumMode").asText()).isEqualTo("BUILD");
        assertThat(item.required("effect").asText()).isEqualTo("DISPATCH");
        assertThat(item.required("origin").asText()).isEqualTo("SCOPED_OPERATIONS");
        assertThat(item.required("scope").asText()).isEqualTo("BOUND");
        assertThat(page(snapshot, "{\"id\":\"executeScript\"}").at("/tools/0")).isEqualTo(item);
        assertThat(page(snapshot, "{\"module\":\"hosts\",\"group\":\"execution.scripts\"}").required("tools")).isEmpty();
        assertThat(page(snapshot, "{\"id\":\"executescript\"}").required("modules")).isEmpty();
        assertThat(page(snapshot, "{\"module\":\"hosts\",\"cursor\":\"executeScript\"}").path("status").asText())
                .isEqualTo("INVALID_CURSOR");
        assertThat(snapshot.dispatch().get("manageTools").call("""
                {"operation":"bind","groupIds":["execution.scripts"]}
                """)).contains("NEXT_STEP");
        var next = turn.freeze();
        assertThat(next.names()).contains("getTaskOutput", "executeScript", "getTaskStatus").doesNotContain("getTaskDetail");
        if (mode == ChatExecutionMode.PLAN) {
            var denied = JSON.readTree(next.dispatch().get("executeScript").call("{}"));
            assertThat(denied.required("requiredMode").asText()).isEqualTo("BUILD");
            assertThat(denied.required("executed").booleanValue()).isFalse();
        } else assertThat(next.dispatch().get("executeScript")).isSameAs(execute);
        verify(execute, never()).call(anyString());
    }

    @Test void mixedChangesDeduplicateInOneRevisionAndGroupUnbindKeepsDiscovery() throws Exception {
        var registry = new CapabilityRegistry(ChatExecutionMode.BUILD, ScopeKind.GLOBAL, true);
        registry.register(Origin.WORKFLOW, tool("readWorkflow"));
        registry.register(Origin.USER_QUESTION, tool("askUser"));
        registry.register(Origin.WORKFLOW, tool("saveWorkflowDraft"));
        var all = registry.entries().stream().map(Entry::identity).toList();
        var store = mock(SessionToolBindings.class);
        when(store.open(eq("session"), anyList())).thenReturn(new Selection(8, List.of()));
        when(store.replace("session", 8, all)).thenReturn(new Selection(9, all));
        when(store.replace("session", 9, List.of())).thenReturn(new Selection(10, List.of()));
        var turn = new TurnToolContext(registry, true, null, store, "session");
        var first = turn.freeze();
        var manage = first.dispatch().get("manageTools");
        for (String bad : List.of("{\"operation\":\"bind\",\"groupIds\":[\"execution.workflow\",\"ops.rules\"]}",
                "{\"operation\":\"bind\",\"ids\":[\"missing\"],\"groupIds\":[\"execution.workflow\"]}")) {
            assertThat(manage.call(bad)).contains("UNAVAILABLE");
        }
        verify(store, never()).replace(anyString(), anyLong(), anyList());
        var receipt = JSON.readTree(manage.call("""
                {"operation":"bind","ids":["readWorkflow","readWorkflow"],
                 "groupIds":["execution.workflow","execution.workflow","session.control"]}
                """));
        assertThat(receipt.required("revision").longValue()).isEqualTo(9);
        assertThat(first.names()).containsExactly("toolCatalog", "manageTools");
        var second = turn.freeze();
        assertThat(page(second, "{}").required("tools")).allMatch(item -> item.required("bound").booleanValue());
        var unbound = JSON.readTree(manage.call("""
                {"operation":"unbind","ids":["saveWorkflowDraft"],"groupIds":["session.control","execution.workflow"]}
                """));
        assertThat(unbound.required("revision").longValue()).isEqualTo(10);
        assertThat(second.names()).contains("readWorkflow", "saveWorkflowDraft", "askUser");
        assertThat(turn.freeze().names()).containsExactly("toolCatalog", "manageTools");
        verify(store, times(2)).replace(anyString(), anyLong(), anyList());
    }

    @Test void capacityAndStaleRevisionApplyToTheWholeExpansionIncludingOffPageMembers() throws Exception {
        var registry = new CapabilityRegistry(ChatExecutionMode.BUILD, ScopeKind.GLOBAL, true);
        registry.register(Origin.AUDIT, tool("queryAuditLogs"));
        registry.register(Origin.WORKFLOW, tool("readWorkflow"), tool("saveWorkflowDraft"));
        var all = registry.entries().stream().map(Entry::identity).toList();
        var store = mock(SessionToolBindings.class);
        when(store.open(eq("session"), anyList())).thenReturn(new Selection(4, List.of()));
        var small = new TurnToolContext(registry, true, null, store, "session", 4);
        var ids = List.of("queryAuditLogs");
        var groups = List.of("execution.workflow");
        assertThat(page(small.freeze(), "{\"group\":\"execution.workflow\",\"limit\":1}").has("nextCursor")).isTrue();
        assertThat(small.manage("bind", ids, groups)).containsEntry("status", "NO_CAPACITY").containsEntry("revision", 4L);
        assertThat(small.freeze().names()).containsExactly("toolCatalog", "manageTools");
        verify(store, never()).replace(anyString(), anyLong(), anyList());

        var larger = new TurnToolContext(registry, true, null, store, "session", 5);
        when(store.replace("session", 4, all)).thenReturn(new Selection(5, List.of(all.get(1))));
        assertThat(larger.manage("bind", ids, groups)).containsEntry("status", "CONFLICT").containsEntry("revision", 5L);
        assertThat(larger.freeze().names()).containsExactly("readWorkflow", "toolCatalog", "manageTools");
        verify(store).replace(anyString(), anyLong(), anyList());
    }

    @Test void aggregationChangesVisibleMembersWithoutRestoringLegacyCallbacks() throws Exception {
        var registry = new CapabilityRegistry(ChatExecutionMode.PLAN, ScopeKind.GLOBAL, true);
        registry.register(Origin.PROJECT_KNOWLEDGE, tool("saveProjectNote"));
        registry.register(Origin.SESSION_TODO, tool("writeSessionTodos"));
        registry.register(Origin.TIME, tool("getCurrentTime"));
        registry.register(Origin.FILES, tool("findFiles"), tool("readFile"));
        var legacy = new TurnToolContext(registry, true, null).freeze();
        assertThat(ids(page(legacy, "{\"group\":\"session.notes\"}").required("tools")))
                .containsExactly("saveProjectNote", "writeSessionTodos");
        assertThat(ids(page(legacy, "{\"module\":\"utility\"}").required("tools"))).containsExactly("getCurrentTime");
        registry.groupOperations();
        var current = new TurnToolContext(registry, true, null);
        var snapshot = current.freeze();
        assertThat(ids(page(snapshot, "{\"group\":\"session.notes\"}").required("tools")))
                .containsExactly("notebook", "sessionTodos");
        assertThat(ids(page(snapshot, "{\"module\":\"utility\"}").required("tools"))).containsExactly("utilities");
        assertThat(ids(page(snapshot, "{\"group\":\"records.files\"}").required("tools"))).containsExactly("findFiles", "readFile");
        assertThat(current.manage("bind", List.of("writeSessionTodos"))).containsEntry("status", "UNAVAILABLE");
    }

    @Test void aNamesakeFromAnotherSourceCannotBeChangedByGroup() throws Exception {
        var prior = new CapabilityRegistry(ChatExecutionMode.BUILD, ScopeKind.GLOBAL);
        prior.registerSource(Origin.LOCAL_KNOWLEDGE, "previous", tool("searchKnowledge"));
        var registry = new CapabilityRegistry(ChatExecutionMode.BUILD, ScopeKind.GLOBAL);
        registry.registerSource(Origin.LOCAL_KNOWLEDGE, "current", tool("searchKnowledge"), tool("readKnowledgeBlock"));
        registry.register(Origin.WORKFLOW, tool("readWorkflow"));
        var store = mock(SessionToolBindings.class);
        var original = new Selection(5, List.of(prior.entries().get(0).identity()));
        when(store.open(eq("session"), anyList())).thenReturn(original);
        var turn = new TurnToolContext(registry, true, null, store, "session");
        var batch = turn.freeze();
        var tools = page(batch, "{\"group\":\"records.knowledge\"}").required("tools");
        assertThat(tools).hasSize(2).noneMatch(item -> item.required("bound").asBoolean());
        for (var op : List.of("bind", "unbind")) {
            assertThat(turn.manage(op, List.of("readWorkflow"), List.of("records.knowledge")))
                    .containsEntry("status", "UNAVAILABLE").containsEntry("revision", 5L);
        }
        verify(store, never()).replace(anyString(), anyLong(), anyList());
        assertThat(turn.freeze().names()).containsExactly("toolCatalog", "manageTools");
    }

    @ParameterizedTest @EnumSource(ChatExecutionMode.class)
    void pagesAllLocalMcpIdentitiesAndRedactsDefinitionsEvenAfterBinding(ChatExecutionMode mode) throws Exception {
        var registry = new CapabilityRegistry(mode, ScopeKind.GLOBAL, true);
        var skills = mock(SkillChatTool.class);
        when(skills.getToolDefinition()).thenReturn(ToolDefinition.builder().name("loadDocumentSkill")
                .description("hidden-skill-id").inputSchema("{\"type\":\"object\"}").build());
        registry.register(Origin.DOCUMENT_SKILL, skills);
        var lookups = IntStream.range(0, 133).mapToObj(index -> new ExtensionService.ChatLookup("source-" + index,
                "same-name", "https://hidden-endpoint.example", 1, "reviewed")).toList();
        var context = mock(AiToolContext.class);
        var extensions = mock(ExtensionService.class);
        var questions = mock(AiChatQuestionService.class);
        when(extensions.chatLookups(context, null)).thenReturn(lookups);
        registry.register(Origin.MCP, new McpChatTools(extensions, questions, null).callbacks(context));
        var store = mock(SessionToolBindings.class);
        when(store.open(eq("session"), anyList())).thenReturn(new Selection(1, List.of()));
        var turn = new TurnToolContext(registry, true, null, store, "session");
        var first = turn.freeze();
        var seen = new ArrayList<String>();
        var filters = JSON.createObjectNode().put("group", "network.mcp").put("limit", 7);
        while (true) {
            var page = page(first, filters.toString());
            assertThat(page.toString()).doesNotContain("hidden-endpoint", "same-name", "definitionDigest");
            assertThat(page.required("tools")).hasSizeBetween(1, 7)
                    .allMatch(item -> item.required("minimumMode").asText().equals("BUILD") && !item.required("bound").asBoolean());
            seen.addAll(ids(page.required("tools")));
            assertThat(seen.size()).isLessThanOrEqualTo(lookups.size());
            if (!page.has("nextCursor")) break;
            filters.set("cursor", page.get("nextCursor"));
        }
        assertThat(seen).containsExactlyElementsOf(lookups.stream().map(ExtensionService.ChatLookup::callbackName).sorted().toList());
        var selected = page(first, "{\"connectionId\":\"source-130\"}");
        assertThat(ids(selected.required("tools"))).containsExactly(lookups.get(130).callbackName());
        assertThat(selected.at("/tools/0/connectionId").asText()).isEqualTo("source-130");
        assertThat(page(first, "{\"connectionId\":\"source-133\"}").required("tools")).isEmpty();
        assertThat(turn.manage("bind", List.of("loadDocumentSkill"), List.of("network.mcp")))
                .containsEntry("status", "UNAVAILABLE");
        var chosen = registry.entries().stream().filter(entry -> entry.origin() == Origin.DOCUMENT_SKILL
                || entry.name().equals(seen.get(0))).map(Entry::identity).toList();
        when(store.replace("session", 1, chosen)).thenReturn(new Selection(2, chosen));
        assertThat(turn.manage("bind", List.of("loadDocumentSkill", seen.get(0)))).containsEntry("status", "NEXT_STEP");
        var next = turn.freeze();
        assertThat(next.names()).containsExactlyInAnyOrder("toolCatalog", "manageTools", "loadDocumentSkill", seen.get(0));
        var root = page(next, "{}");
        assertThat(root.toString()).doesNotContain("hidden-skill-id", "hidden-endpoint", "same-name");
        assertThat(root.required("tools")).filteredOn(item -> item.required("bound").booleanValue())
                .extracting(item -> item.required("id").asText()).containsExactlyInAnyOrderElementsOf(next.names());
        verify(extensions).chatLookups(context, null);
        verifyNoMoreInteractions(extensions);
        verifyNoInteractions(questions);
        verify(skills, never()).call(anyString());
    }

    @Test void malformedRequestsDoNotBroadenFiltersOrApplyPartialChanges() {
        var registry = new CapabilityRegistry(ChatExecutionMode.BUILD, ScopeKind.GLOBAL);
        registry.register(Origin.WORKFLOW, tool("readWorkflow"));
        var turn = new TurnToolContext(registry, true, null);
        var controls = turn.freeze().dispatch();
        for (var args : List.of("null", "{\"module\":null}", "{\"group\":[]}", "{\"id\":\" \"}", "{\"cursor\":1}",
                "{\"limit\":0}", "{\"limit\":1.5}", "{\"limit\":2147483648}", "{\"query\":\"execution\"}", "{} {}")) {
            assertThat(controls.get("toolCatalog").call(args)).contains("INVALID_ARGUMENTS");
        }
        for (var fields : List.of("\"ids\":[]", "\"groupIds\":[\" \"]", "\"ids\":[\"readWorkflow\"],\"groupIds\":[null]",
                "\"ids\":[\"readWorkflow\"],\"ids\":[\"readWorkflow\"]", "\"groupIds\":[\"execution.workflow\"],\"other\":true")) {
            assertThat(controls.get("manageTools").call("{\"operation\":\"bind\"," + fields + "}")).contains("INVALID_ARGUMENTS");
        }
        assertThat(turn.freeze().names()).doesNotContain("readWorkflow");
    }
}
