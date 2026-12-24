package com.easyshell.server.ai.orchestrator;

import com.easyshell.server.ai.capability.CapabilityRegistry;
import com.easyshell.server.ai.context.PlanToolPolicy.Origin;
import com.easyshell.server.ai.extension.skill.SkillScriptTools;
import com.easyshell.server.ai.orchestrator.ContinuationPayload.MessagePayload;
import com.easyshell.server.ai.orchestrator.ContinuationPayload.ToolCallPayload;
import com.easyshell.server.ai.orchestrator.ContinuationPayload.ToolResponsePayload;
import com.easyshell.server.ai.service.ChatSessionLinks;
import com.easyshell.server.ai.service.ShellInvocationService;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;

import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.function.IntFunction;

/** A suspension splits exactly one assistant batch into a completed prefix, one wait and an untouched suffix. */
public final class SuspendedToolBatch {
    private static final MessagePayload PLAIN = new MessagePayload("user", null, List.of(), List.of(), null);

    private SuspendedToolBatch() {}

    /** Check the wire lists before response names, duplicates and order can be lost in a map. */
    public static boolean matches(ContinuationPayload payload, String kind, String id, String name) {
        if (!waitTool(kind, name) || payload.loop() == null || payload.completedResponses() == null
                || payload.turnToolCalls() == null || payload.messages() == null || payload.messages().isEmpty()) return false;
        var calls = payload.turnToolCalls();
        int pending = payload.completedResponses().size();
        if (SkillScriptTools.NAME.equals(name) && (!scriptTurn(payload.turnState()) || !payload.enableTools()
                || !"BUILD".equals(payload.executionMode()) || payload.subAgent() != null || payload.plan() != null
                || payload.selectedMcpId() != null || payload.selectedKnowledgeBaseId() != null
                || !ContinuationPayload.scope(new AiToolContext.Global()).equals(payload.scope()))) {
            return false;
        }
        if (payload.payloadVersion() == 1) {
            // Older waits can lack the application invocation ID, never the provider identity.
            if (!Objects.equals(id, payload.pendingToolCallId()) || !identities(calls)
                    || !pending(calls, pending, id, name) || !paired(calls, payload.completedResponses())
                    || payload.pendingInvocationId() != null && payload.pendingInvocationId().isBlank()) return false;
        } else if (!payload.matchesPendingCall(id, name)) return false;
        if (!calls.subList(pending + 1, calls.size()).equals(payload.remainingCalls())) return false;

        var history = payload.messages();
        var last = history.get(history.size() - 1);
        if (last == null || !"assistant".equals(last.role()) || !calls.equals(last.toolCalls())
                || last.toolResponses() == null || !last.toolResponses().isEmpty()) return false;
        return complete(history.size() - 1, history::get);
    }

    private static boolean complete(int end, IntFunction<MessagePayload> at) {
        List<ToolCallPayload> open = null;
        for (int i = 0; i < end; i++) {
            var message = at.apply(i);
            if (message == null || message.toolCalls() == null || message.toolResponses() == null) return false;
            if (open != null) {
                if (!"tool".equals(message.role()) || !message.toolCalls().isEmpty()
                        || message.toolResponses().size() != open.size() || !paired(open, message.toolResponses())) return false;
                open = null;
            } else if ("tool".equals(message.role()) || !message.toolResponses().isEmpty()) {
                return false;
            } else if (!message.toolCalls().isEmpty()) {
                if (!"assistant".equals(message.role()) || !identities(message.toolCalls())) return false;
                open = message.toolCalls();
            }
        }
        return open == null;
    }

    /** Replay arguments can be scrubbed. The model must still receive the exact ordered call identities. */
    static int requireReplay(ContinuationResume resume, List<Message> messages) {
        var calls = resume.turnToolCalls();
        var completed = resume.completedResponses();
        if (SkillScriptTools.NAME.equals(resume.pendingToolName()) && (!scriptTurn(resume.turnState())
                || resume.subAgent() != null || resume.continuationId() == null || resume.continuationId().isBlank()
                || resume.pendingInvocationId() == null || resume.pendingInvocationId().isBlank())) throw invalid();
        if (!waitTool(resume.waitKind(), resume.pendingToolName()) || calls == null || !identities(calls)
                || completed == null || !pending(calls, completed.size(), resume.pendingToolCallId(), resume.pendingToolName())
                || messages == null || messages.isEmpty() || !complete(messages.size() - 1,
                        i -> envelope(messages.get(i)))
                || !(messages.get(messages.size() - 1) instanceof AssistantMessage assistant)
                || assistant.getToolCalls().size() != calls.size()) throw invalid();
        for (int i = 0; i < calls.size(); i++) {
            var call = calls.get(i);
            var projected = assistant.getToolCalls().get(i);
            if (!call.id().equals(projected.id()) || !call.name().equals(projected.name())
                    || !Objects.equals(call.type(), projected.type())
                    || i < completed.size() && completed.get(call.id()) == null) throw invalid();
        }
        return completed.size();
    }

    private static MessagePayload envelope(Message message) {
        if (message == null) return null;
        if (message instanceof AssistantMessage assistant && assistant.hasToolCalls()) {
            return new MessagePayload("assistant", null, assistant.getToolCalls().stream()
                    .map(ContinuationPayload::call).toList(), List.of(), null);
        }
        return message instanceof ToolResponseMessage ? ContinuationPayload.message(message) : PLAIN;
    }

    /** Scoped projection changes only arguments; never infer the remaining calls from their count. */
    static List<ToolCallPayload> remaining(List<AssistantMessage.ToolCall> calls,
                                           ToolDispatchLoop.Suspension suspension, int pending, ScopedReply scope) {
        var wait = suspension.pendingCall();
        if (pending >= calls.size() || !calls.get(pending).equals(scope == null ? wait : scope.project(wait))) throw invalid();
        var suffix = calls.subList(pending + 1, calls.size());
        var remaining = suspension.remainingCalls();
        if (scope != null) remaining = remaining.stream().map(scope::project).toList();
        if (!suffix.equals(remaining)) throw invalid();
        return suffix.stream().map(ContinuationPayload::call).toList();
    }

    private static boolean waitTool(String kind, String name) {
        return "RISK_CONFIRMATION".equals(kind) && ShellInvocationService.isShellTool(name)
                || "QUESTION".equals(kind) && ("askUser".equals(name) || SkillScriptTools.NAME.equals(name)
                || name != null && name.startsWith("mcpLookup_"));
    }

    private static boolean scriptTurn(ContinuationPayload.TurnState state) {
        if (state == null || !state.siteInteractive() || !state.interactiveChat() || state.interactiveHostInventory()
                || state.relayChat() || state.reviewOnly() || state.retrievalOnly() || state.incidentRef() != null
                || state.connectorId() != null || state.selectedSkill() != null || !ChatSessionLinks.NONE.equals(state.links())
                || state.tools() == null) return false;
        var scripts = state.tools().batch().stream().filter(identity -> identity.origin() == Origin.SKILL_SCRIPT
                || SkillScriptTools.NAME.equals(identity.capabilityKey())).toList();
        if (scripts.size() != 1) return false;
        var identity = scripts.get(0);
        return identity.origin() == Origin.SKILL_SCRIPT && SkillScriptTools.NAME.equals(identity.capabilityKey())
                && identity.effect() == CapabilityRegistry.Effect.DISPATCH && identity.scopeKind() == CapabilityRegistry.ScopeKind.SOURCE
                && identity.contractVersion() == 1 && identity.revision() != null && !identity.revision().isBlank()
                && identity.definitionDigest() != null && !identity.definitionDigest().isBlank();
    }

    private static boolean identities(List<ToolCallPayload> calls) {
        var ids = new HashSet<String>();
        for (var call : calls) {
            if (call == null || call.id() == null || call.id().isBlank() || !ids.add(call.id())
                    || call.name() == null || call.name().isBlank()) return false;
        }
        return true;
    }

    private static boolean pending(List<ToolCallPayload> calls, int index, String id, String name) {
        return index < calls.size() && calls.get(index).id().equals(id) && calls.get(index).name().equals(name);
    }

    private static boolean paired(List<ToolCallPayload> calls, List<ToolResponsePayload> responses) {
        for (int i = 0; i < responses.size(); i++) {
            var response = responses.get(i);
            if (response == null || !calls.get(i).id().equals(response.id())
                    || !calls.get(i).name().equals(response.name())) return false;
        }
        return true;
    }

    private static IllegalStateException invalid() {
        return new IllegalStateException("Invalid suspended tool batch");
    }
}
