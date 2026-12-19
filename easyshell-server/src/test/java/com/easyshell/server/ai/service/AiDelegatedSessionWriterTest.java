package com.easyshell.server.ai.service;

import com.easyshell.server.ai.agent.AgentDefinition;
import com.easyshell.server.ai.model.entity.AiChatMessage;
import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.orchestrator.OrchestrationRun;
import com.easyshell.server.ai.orchestrator.ToolOutcome;
import com.easyshell.server.ai.repository.AiChatMessageRepository;
import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.ai.resource.ResourceScope;
import com.easyshell.server.ai.resource.ResourceType;
import com.easyshell.server.ai.security.AiSessionAccess;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.easyshell.server.security.LiteUserAccess;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AiDelegatedSessionWriterTest {
    private final AiChatSessionRepository sessions = mock(AiChatSessionRepository.class);
    private final AiChatMessageRepository messages = mock(AiChatMessageRepository.class);
    private final LiteUserAccess users = mock(LiteUserAccess.class);
    private final com.easyshell.server.service.AuditLogService audit = mock(com.easyshell.server.service.AuditLogService.class);
    private final AiSessionWorkspaceService workspaces = new AiSessionWorkspaceService(sessions,
            mock(com.easyshell.server.repository.ClusterRepository.class), users);
    private final com.easyshell.server.ai.resource.ResourceAgentService resources =
            mock(com.easyshell.server.ai.resource.ResourceAgentService.class);
    private final AiDelegatedSessionWriter writer = new AiDelegatedSessionWriter(
            sessions, messages, users, new ObjectMapper(), new SensitiveDataFilter(), audit, workspaces, resources,
            mock(HistoryReceipts.class));

    @org.junit.jupiter.api.BeforeEach void exactProof() {
        when(resources.requireExactReadScopeInCurrentTransaction(any())).thenAnswer(call -> call.getArgument(0));
    }

    private AiToolContext create(AiToolContext parent, AgentDefinition agent, String title, String prompt) {
        var child = writer.newChild(parent);
        var task = writer.create(parent, child.sessionId(), agent, title, prompt);
        assertThat(task.getSessionId()).isEqualTo(child.sessionId());
        assertThat(task.getRole()).isEqualTo("user");
        return child;
    }

    @Test void childInheritsExactScopeAndPersistsDefinitionAndTask() {
        var parent = new AiChatSession();
        parent.setId("parent");
        parent.setResourceAgentId("resource");
        when(sessions.findByIdForUpdate("parent")).thenReturn(Optional.of(parent));
        var scope = new ResourceScope("resource", ResourceType.HOST, "host", 2, 7L, "ip",
                List.of(new ResourceScope.HostTarget("host", 2)));
        var context = new AiToolContext(7L, "ip", "parent", new AiToolContext.Resource(scope));
        var agent = definition();

        var childContext = create(context, agent, "task", "read host");

        assertThat(childContext.scope()).isSameAs(context.scope());
        assertThat(childContext.sessionId()).isNotEqualTo("parent");
        var child = ArgumentCaptor.forClass(AiChatSession.class);
        verify(sessions).saveAndFlush(child.capture());
        assertThat(child.getValue().getParentSessionId()).isEqualTo("parent");
        assertThat(child.getValue().getResourceAgentId()).isEqualTo("resource");
        assertThat(child.getValue().getWorkspaceClusterId()).isNull();
        assertThatThrownBy(() -> AiSessionAccess.requireUserWritable(child.getValue()))
                .hasMessageContaining("read-only");
        var transcript = ArgumentCaptor.forClass(AiChatMessage.class);
        verify(messages, times(2)).save(transcript.capture());
        assertThat(transcript.getAllValues().get(0).getProcessData())
                .contains("maxIterations", "permissions", "resourceGeneration", "systemPrompt");
        assertThat(transcript.getAllValues().get(1).getContent()).isEqualTo("read host");
        verify(audit).logSync(eq(7L), isNull(), eq("AI_DELEGATE_START"), eq("ai_chat_session"),
                eq(childContext.sessionId()), eq("parentSessionId=parent"), eq("ip"), eq("success"));
    }

    @Test void globalContextCannotWidenBoundParent() {
        var parent = new AiChatSession();
        parent.setResourceAgentId("resource");
        when(sessions.findByIdForUpdate("parent")).thenReturn(Optional.of(parent));
        assertThatThrownBy(() -> create(new AiToolContext(7L, "ip", "parent", new AiToolContext.Global()),
                definition(), "task", "prompt")).hasMessageContaining("scope");
        verifyNoInteractions(messages);
        verify(sessions, never()).saveAndFlush(any());
    }

    @Test void planChildFreezesModeAndRejectsReplacementByBuildOnExecutionAndCompletion() {
        var parent = new AiChatSession(); parent.setId("parent");
        when(sessions.findByIdForUpdate("parent")).thenReturn(Optional.of(parent));
        var context = new AiToolContext(7L, "ip", "parent", new AiToolContext.Global(),
                com.easyshell.server.ai.context.ChatExecutionMode.PLAN);
        var childContext = create(context, definition(), "task", "prompt");
        assertThat(childContext.executionMode()).isEqualTo(com.easyshell.server.ai.context.ChatExecutionMode.PLAN);
        var child = ArgumentCaptor.forClass(AiChatSession.class);
        verify(sessions).saveAndFlush(child.capture());
        var transcript = ArgumentCaptor.forClass(AiChatMessage.class);
        verify(messages, times(2)).save(transcript.capture());
        assertThat(transcript.getAllValues()).allSatisfy(message ->
                assertThat(message.getProcessData()).contains("\"executionMode\":\"PLAN\""));
        when(sessions.findById(childContext.sessionId())).thenReturn(Optional.of(child.getValue()));
        when(sessions.findByIdForUpdate(childContext.sessionId())).thenReturn(Optional.of(child.getValue()));
        when(messages.findBySessionIdOrderByCreatedAtAsc(childContext.sessionId())).thenReturn(transcript.getAllValues());
        writer.requireExecution(childContext);
        var forged = new AiToolContext(7L, "ip", childContext.sessionId(), childContext.scope());
        assertThatThrownBy(() -> writer.requireExecution(forged)).hasMessageContaining("frozen scope changed");
        assertThatThrownBy(() -> create(forged, definition(), "nested", "prompt"))
                .hasMessageContaining("frozen scope changed");
        assertThatThrownBy(() -> writer.complete(forged, "answer", "success")).hasMessageContaining("frozen scope changed");
        verify(messages, times(2)).save(any());
    }

    @Test
    void globalDelegationRetainsGlobalScope() {
        Long workspace = null;
        var parent = new AiChatSession();
        parent.setId("parent");
        parent.setWorkspaceClusterId(workspace);
        when(sessions.findByIdForUpdate("parent")).thenReturn(Optional.of(parent));
        var context = new AiToolContext(7L, "ip", "parent", new AiToolContext.Global());

        var childContext = create(context, definition(), "task", "prompt");

        var child = ArgumentCaptor.forClass(AiChatSession.class);
        verify(sessions).saveAndFlush(child.capture());
        assertThat(child.getValue().getWorkspaceClusterId()).isEqualTo(workspace);
        assertThat(child.getValue().getResourceAgentId()).isNull();
        assertThat(childContext.scope()).isSameAs(context.scope());
        assertThat(AiChatService.toSessionVO(child.getValue()).getWorkspaceClusterId()).isEqualTo(workspace);
    }

    @Test void disabledActorCannotCreateChild() {
        doThrow(new IllegalStateException("disabled")).when(users).requireActive(7L);
        assertThatThrownBy(() -> create(new AiToolContext(7L, "ip", "parent", new AiToolContext.Global()),
                definition(), "task", "prompt")).hasMessage("disabled");
        verifyNoInteractions(sessions, messages);
    }

    private AiToolContext workspaceContext(String clusterId) {
        return new AiToolContext(7L, "ip", "parent", new AiToolContext.Resource(new ResourceScope(
                "cluster-resource", ResourceType.CLUSTER, clusterId, 0, 7L, "ip",
                List.of(new ResourceScope.HostTarget("host", 3)), 9L)));
    }

    private AiChatSession workspaceParent() {
        var parent = new AiChatSession(); parent.setId("parent"); parent.setWorkspaceClusterId(41L);
        when(sessions.findByIdForUpdate("parent")).thenReturn(Optional.of(parent));
        return parent;
    }

    @Test void workspaceRootDelegatesWithVerifiedClusterBindingAndChildExecutionRechecksIt() {
        var parent = workspaceParent();
        var context = workspaceContext("41");
        var childContext = create(context, definition(), "task", "prompt");
        var saved = ArgumentCaptor.forClass(AiChatSession.class);
        verify(sessions).saveAndFlush(saved.capture());
        var child = saved.getValue();
        assertThat(parent.getResourceAgentId()).isNull();
        assertThat(child.getResourceAgentId()).isEqualTo("cluster-resource");
        assertThat(child.getWorkspaceClusterId()).isEqualTo(41L);
        assertThat(childContext.scope()).isSameAs(context.scope());
        when(sessions.findById(child.getId())).thenReturn(Optional.of(child));
        var transcript = ArgumentCaptor.forClass(AiChatMessage.class);
        verify(messages, times(2)).save(transcript.capture());
        when(messages.findBySessionIdOrderByCreatedAtAsc(child.getId())).thenReturn(transcript.getAllValues());
        writer.requireExecution(childContext);
        var proof = ((AiToolContext.Resource) context.scope()).value();
        verify(resources, times(2)).requireExactReadScopeInCurrentTransaction(proof);
        child.setWorkspaceClusterId(42L);
        assertThatThrownBy(() -> writer.requireExecution(childContext)).hasMessageContaining("workspace cluster");
    }

    @Test void workspaceCannotDelegateGlobalHostOrAnotherClusterScope() {
        workspaceParent();
        assertThatThrownBy(() -> create(new AiToolContext(7L, "ip", "parent", new AiToolContext.Global()),
                definition(), "task", "prompt")).hasMessageContaining("scope");
        assertThatThrownBy(() -> create(workspaceContext("42"), definition(), "task", "prompt"))
                .hasMessageContaining("workspace cluster");
        var host = new ResourceScope("host-resource", ResourceType.HOST, "host", 3, 7L, "ip",
                List.of(new ResourceScope.HostTarget("host", 3)));
        assertThatThrownBy(() -> create(new AiToolContext(7L, "ip", "parent", new AiToolContext.Resource(host)),
                definition(), "task", "prompt")).hasMessageContaining("workspace cluster");
        verify(sessions, never()).saveAndFlush(any());
        verifyNoInteractions(messages);
    }

    @Test void selectedChildFreezesIntersectionAndCannotExecuteOrDelegateWithFullParentProof() {
        workspaceParent();
        var proof = new ResourceScope("cluster-resource", ResourceType.CLUSTER, "41", 0, 7L, "ip",
                List.of(new ResourceScope.HostTarget("a", 1), new ResourceScope.HostTarget("b", 2),
                        new ResourceScope.HostTarget("outside", 3)), 9L);
        var selection = com.easyshell.server.ai.tool.scope.ResourceSelection.select(proof, List.of("a", "b"));
        var parent = new AiToolContext(7L, "ip", "parent", new AiToolContext.Selected(selection));
        var childContext = create(parent, definition(), "task", "prompt");
        var saved = ArgumentCaptor.forClass(AiChatSession.class);
        verify(sessions).saveAndFlush(saved.capture());
        var child = saved.getValue();
        when(sessions.findById(child.getId())).thenReturn(Optional.of(child));
        when(sessions.findByIdForUpdate(child.getId())).thenReturn(Optional.of(child));
        var transcript = ArgumentCaptor.forClass(AiChatMessage.class);
        verify(messages, times(2)).save(transcript.capture());
        when(messages.findBySessionIdOrderByCreatedAtAsc(child.getId())).thenReturn(transcript.getAllValues());
        assertThat(childContext.scope()).isSameAs(parent.scope());
        assertThat(transcript.getAllValues().get(0).getProcessData()).contains("SELECTED", "selectedHosts", "parentProof");
        writer.requireExecution(childContext);
        var widened = new AiToolContext(7L, "ip", child.getId(), new AiToolContext.Resource(proof));
        assertThatThrownBy(() -> writer.requireExecution(widened)).hasMessageContaining("frozen scope changed");
        assertThatThrownBy(() -> create(widened, definition(), "task", "prompt"))
                .hasMessageContaining("frozen scope changed");
        verify(sessions, times(1)).saveAndFlush(any());
    }

    @Test void staleOrForgedProofCannotCreateOrExecuteChild() {
        workspaceParent();
        var context = workspaceContext("41");
        doThrow(new com.easyshell.server.common.exception.BusinessException(409, "Resource scope changed"))
                .when(resources).requireExactReadScopeInCurrentTransaction(any());
        assertThatThrownBy(() -> create(context, definition(), "task", "prompt"))
                .hasMessageContaining("scope changed");
        verify(sessions, never()).saveAndFlush(any());
        verifyNoInteractions(messages);
        var child = new AiChatSession(); child.setId("child"); child.setParentSessionId("parent");
        child.setWorkspaceClusterId(41L); child.setResourceAgentId("cluster-resource");
        when(sessions.findById("child")).thenReturn(Optional.of(child));
        assertThatThrownBy(() -> writer.requireExecution(new AiToolContext(7L, "ip", "child", context.scope())))
                .hasMessageContaining("scope changed");
        assertThatThrownBy(() -> writer.requireExecution(new AiToolContext(7L, "ip", "child", new AiToolContext.Global())))
                .hasMessageContaining("scope");
    }

    @Test void completionSynchronouslyAuditsCancelledChildWithoutTaskContent() {
        assertCompletionStatus("cancelled");
    }

    @Test void waitingChildPersistsTheWaitInBothTranscriptAndAudit() {
        assertCompletionStatus("waiting_input");
    }

    private void assertCompletionStatus(String status) {
        var child = new AiChatSession();
        child.setId("child");
        child.setParentSessionId("parent");
        when(sessions.findByIdForUpdate("child")).thenReturn(Optional.of(child));
        when(messages.countBySessionId("child")).thenReturn(3L);
        var snapshot = new AiChatMessage(); snapshot.setRole("system");
        snapshot.setProcessData("{\"agentDefinition\":{},\"scope\":{\"kind\":\"GLOBAL\"},\"executionMode\":\"BUILD\"}");
        when(messages.findBySessionIdOrderByCreatedAtAsc("child")).thenReturn(List.of(snapshot));
        var context = new AiToolContext(7L, "ip", "child", new AiToolContext.Global());
        var run = new OrchestrationRun();
        var id = run.newToolInvocationId();
        var receipt = new ToolOutcome(id, "notebook", ToolOutcome.Status.UNKNOWN, "OUTCOME_UNKNOWN");
        run.recordToolCall(id, "notebook", "PRIVATE-args");
        run.recordToolResult(id, "notebook", "PRIVATE-result", receipt);
        writer.complete(context, "private task answer", status, run.snapshotSegment().segments());
        verify(audit).logSync(7L, null, "AI_DELEGATE_COMPLETE", "ai_chat_session", "child",
                "parentSessionId=parent", "ip", status);
        var message = ArgumentCaptor.forClass(AiChatMessage.class);
        verify(messages).save(message.capture());
        var data = message.getValue().getProcessData();
        assertThat(data).contains("\"delegationStatus\":\"" + status + "\"").doesNotContain("PRIVATE-");
        assertThat(ChatMessageServerSegments.mergeClientProcessData(data, "{\"delegationStatus\":\"forged\"}"))
                .contains("\"delegationStatus\":\"" + status + "\"").doesNotContain("forged");
        assertThat(ChatMessageServerSegments.readServerSegments(data)).singleElement()
                .satisfies(segment -> assertThat(segment.getToolOutcome()).isEqualTo(receipt));
    }

    @Test void startAuditFailurePropagatesBeforeExecutionCanBeAdmitted() {
        var parent = new AiChatSession();
        parent.setId("parent");
        when(sessions.findByIdForUpdate("parent")).thenReturn(Optional.of(parent));
        doThrow(new IllegalStateException("audit unavailable")).when(audit).logSync(anyLong(), isNull(),
                eq("AI_DELEGATE_START"), anyString(), anyString(), anyString(), anyString(), anyString());
        assertThatThrownBy(() -> create(new AiToolContext(7L, "ip", "parent", new AiToolContext.Global()),
                definition(), "task", "prompt")).hasMessage("audit unavailable");
    }

    @Test void hostSelectionIsFrozenAndCannotChangeProofsOrBecomeGlobal() {
        var parent = new AiChatSession(); parent.setId("parent");
        when(sessions.findByIdForUpdate("parent")).thenReturn(Optional.of(parent));
        var proof = new ResourceScope("host-resource", ResourceType.HOST, "host", 3, 7L, "ip",
                List.of(new ResourceScope.HostTarget("host", 3)));
        var scope = new AiToolContext.Hosts(new com.easyshell.server.ai.tool.scope.HostSelection(List.of(proof)));
        when(resources.requireExactReadScopesInCurrentTransaction(List.of(proof))).thenReturn(List.of(proof));
        var childContext = create(new AiToolContext(7L, "ip", "parent", scope), definition(), "task", "prompt");
        var saved = ArgumentCaptor.forClass(AiChatSession.class);
        verify(sessions).saveAndFlush(saved.capture());
        var child = saved.getValue();
        assertThat(child.getResourceAgentId()).isNull();
        assertThat(child.getWorkspaceClusterId()).isNull();
        assertThat(childContext.scope()).isSameAs(scope);
        when(sessions.findById(child.getId())).thenReturn(Optional.of(child));
        when(sessions.findByIdForUpdate(child.getId())).thenReturn(Optional.of(child));
        var transcript = ArgumentCaptor.forClass(AiChatMessage.class);
        verify(messages, times(2)).save(transcript.capture());
        assertThat(transcript.getAllValues().get(0).getProcessData()).contains("HOST_SELECTION");
        when(messages.findBySessionIdOrderByCreatedAtAsc(child.getId())).thenReturn(transcript.getAllValues());
        writer.requireExecution(childContext);
        verify(resources, times(2)).requireExactReadScopesInCurrentTransaction(List.of(proof));
        var changed = new ResourceScope("host-resource", ResourceType.HOST, "host", 4, 7L, "ip",
                List.of(new ResourceScope.HostTarget("host", 4)));
        // A newly valid host generation still cannot replace the child's frozen proof.
        when(resources.requireExactReadScopesInCurrentTransaction(List.of(changed))).thenReturn(List.of(changed));
        for (var replacement : List.<AiToolContext.Scope>of(new AiToolContext.Global(),
                new AiToolContext.Hosts(new com.easyshell.server.ai.tool.scope.HostSelection(List.of(changed))))) {
            var context = new AiToolContext(7L, "ip", child.getId(), replacement);
            assertThatThrownBy(() -> writer.requireExecution(context)).hasMessageContaining("frozen scope changed");
            assertThatThrownBy(() -> create(context, definition(), "task", "prompt"))
                    .hasMessageContaining("frozen scope changed");
        }
        verify(sessions, times(1)).saveAndFlush(any());
        when(resources.requireExactReadScopesInCurrentTransaction(List.of(proof))).thenReturn(List.of(changed));
        assertThatThrownBy(() -> writer.requireExecution(childContext)).hasMessageContaining("resource scope changed");
    }

    @Test void hostSelectionCannotBindToWorkspaceOrResourceSession() {
        var parent = workspaceParent();
        var scope = new AiToolContext.Hosts(new com.easyshell.server.ai.tool.scope.HostSelection(List.of()));
        var context = new AiToolContext(7L, "ip", "parent", scope);
        assertThatThrownBy(() -> create(context, definition(), "task", "prompt")).hasMessageContaining("scope");
        parent.setWorkspaceClusterId(null);
        parent.setResourceAgentId("resource");
        assertThatThrownBy(() -> create(context, definition(), "task", "prompt")).hasMessageContaining("scope");
        verify(sessions, never()).saveAndFlush(any());
    }

    static AgentDefinition definition() {
        var definition = new AgentDefinition();
        definition.setName("expert");
        definition.setMode("subagent");
        definition.setSystemPrompt("frozen prompt");
        definition.setPermissions("[{\"tool\":\"*\",\"action\":\"allow\"}]");
        return definition;
    }
}
