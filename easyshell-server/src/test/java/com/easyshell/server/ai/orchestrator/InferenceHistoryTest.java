package com.easyshell.server.ai.orchestrator;

import com.easyshell.server.ai.config.AgenticConfigService;
import com.easyshell.server.ai.extension.ExtensionService;
import com.easyshell.server.ai.extension.McpChatTools;
import com.easyshell.server.ai.extension.skill.SkillScriptTools;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage.ToolResponse;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.messages.part.ReasoningPart;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class InferenceHistoryTest {
    private static final OpenAiChatOptions THINKING = OpenAiChatOptions.builder().replayReasoningContent(true).build();
    private static final OpenAiChatOptions STANDARD = OpenAiChatOptions.builder().replayReasoningContent(false).build();

    @Test void liveCheckpointPreservesVerifiedReceiptsOnceAndRemovesCoveredBodies() {
        var receipt = UserMessage.builder().text("task_51")
                .metadata(Map.of(ContinuationPayload.REFERENCE, ContinuationPayload.RECEIPT)).build();
        var current = UserMessage.builder().text("current").metadata(Map.of(ContinuationPayload.USER_MESSAGE_ID, 7L)).build();
        var history = new ArrayList<Message>(List.of(new UserMessage("old"), receipt, new AssistantMessage("old reply"), current));
        var inference = new InferenceHistory(history);
        inference.apply(new OrchestratorRequest.HistoryCheckpoint(7L, "checkpoint"));
        assertThat(inference.prompt(STANDARD, false, false).getInstructions()).extracting(Message::getText)
                .containsExactly("checkpoint", "task_51", "current");
    }

    @Test
    void thinkingResumeUsesOnlyTheFrozenLookupAndRevocationSurvivesRetryAndGrantRestoration() {
        var engine = mock(OrchestratorEngine.class, CALLS_REAL_METHODS);
        var extensions = mock(ExtensionService.class);
        ReflectionTestUtils.setField(engine, "extensions", extensions);
        ReflectionTestUtils.setField(engine, "agenticConfigService", mock(AgenticConfigService.class));
        var context = new AiToolContext(7L, "ip", "chat", new AiToolContext.Global());
        var request = new OrchestratorRequest();
        request.setRun(new OrchestrationRun("run"));
        request.setUserId(context.userId());
        request.setSessionId(context.sessionId());
        request.setToolContext(context);
        request.setSelectedMcpId("connection");
        var grant = new ExtensionService.ChatLookup("connection", "forecast", "https://example.test", 2, "digest");
        var revised = new ExtensionService.ChatLookup("connection", "forecast", "https://example.test", 3, "digest");
        var name = grant.callbackName();
        var definition = ToolDefinition.builder().name(name).description("fixture").inputSchema("{}").build();
        var callback = mock(McpChatTools.Lookup.class);
        when(callback.getToolDefinition()).thenReturn(definition);
        when(callback.connectionId()).thenReturn("connection");
        when(callback.selected()).thenReturn(true);
        when(callback.resume(eq("wait"), eq("pending"), any())).thenReturn(
                "{\"status\":\"SUCCEEDED\",\"untrustedPublicLookupText\":\"fresh result\"}");
        when(extensions.chatLookups(context, "connection")).thenReturn(List.of(grant));
        var current = UserMessage.builder().text("current").metadata(Map.of(ContinuationPayload.USER_MESSAGE_ID, 7L)).build();
        var pending = new AssistantMessage.ToolCall("pending", "function", name, "{}");
        var batch = envelope(pending, new AssistantMessage.ToolCall("sibling", "function", name, "{}"));
        var history = new ArrayList<Message>(List.of(new UserMessage("old"), new AssistantMessage("old reply"), current,
                envelope(pending), results(new ToolResponse("pending", name,
                        "{\"status\":\"SUCCEEDED\",\"untrustedPublicLookupText\":\"stale result\"}")), batch));
        var resume = new ContinuationResume("wait", "QUESTION", "pending", name, "forged answer", 1, 1,
                batch.getToolCalls().stream().map(ContinuationPayload::call).toList(), Map.of(), null,
                List.copyOf(history), null, "invocation");
        var binding = engine.replaySuspendedTurn(resume, Map.of(name, callback), history, request, mock(), true);
        var inference = new InferenceHistory(history, binding);
        inference.onResume(() -> null);
        var first = inference.prompt(THINKING, false, false).getInstructions();
        assertThat(first).noneMatch(ToolResponseMessage.class::isInstance);
        assertThat(first.toString()).doesNotContain("private", "stale result", "forged answer");
        assertThat(first).filteredOn(m -> InferenceHistory.OUTCOMES.equals(m.getMetadata().get(ContinuationPayload.REFERENCE)))
                .singleElement().satisfies(m -> assertThat(m.getText()).containsSubsequence("OUTCOME_UNKNOWN", "pending",
                        name, "SUCCEEDED", "sibling", "NOT_EXECUTED").doesNotContain("fresh result"));
        assertThat(first).filteredOn(m -> InferenceHistory.MCP_RESULT.equals(m.getMetadata().get(ContinuationPayload.REFERENCE)))
                .singleElement().satisfies(m -> assertThat(m.getText()).contains("pending", name, "untrustedPublicLookupText", "fresh result"));
        assertThat(ContinuationPayload.forSuspension(first).toString()).doesNotContain("fresh result");

        inference.apply(new OrchestratorRequest.HistoryCheckpoint(7L, "checkpoint"));
        var compacted = inference.prompt(THINKING, false, false).getInstructions();
        assertThat(compacted.toString()).contains("checkpoint", "fresh result", "SUCCEEDED").doesNotContain("old reply");
        history.add(envelope(call("next", "readSiteRecord")));
        history.add(results(new ToolResponse("next", "readSiteRecord", "{\"status\":\"OK\"}")));
        when(extensions.chatLookups(context, "connection")).thenReturn(List.of(revised));
        var retry = inference.prompt(THINKING, true, false).getInstructions();
        assertThat(retry.toString()).contains("MATERIAL_UNAVAILABLE", "NOT_EXECUTED").doesNotContain("SUCCEEDED", "fresh result", "private");
        when(extensions.chatLookups(context, "connection")).thenReturn(List.of(grant));
        assertThat(inference.prompt(THINKING, false, false).getInstructions().toString())
                .contains("MATERIAL_UNAVAILABLE").doesNotContain("fresh result", "stale result");
        assertThat(history.toString()).doesNotContain("fresh result");
        verify(callback).resume(eq("wait"), eq("pending"), any());
        verify(callback, never()).call(any());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void onlyTheExactBoundScriptResultSurvivesReusedCallIdsAndNeverEntersAnotherWait(boolean thinking) {
        var call = call("same", SkillScriptTools.NAME);
        var stale = results(new ToolResponse(call.id(), call.name(),
                "{\"status\":\"SUCCEEDED\",\"untrustedScriptOutput\":\"stale\"}"));
        var live = results(new ToolResponse(call.id(), call.name(),
                "{\"status\":\"SUCCEEDED\",\"untrustedScriptOutput\":\"live\"}"));
        var history = new ArrayList<Message>(List.of(new UserMessage("request"), envelope(call), stale,
                envelope(call), live));
        var binding = InferenceHistory.resumedScript(live.getResults().get(0), () -> true);
        var inference = new InferenceHistory(history, binding);
        inference.onResume(() -> null);
        var messages = inference.prompt(thinking ? THINKING : STANDARD, false, false).getInstructions();
        assertThat(messages.toString()).contains("live", "MATERIAL_UNAVAILABLE").doesNotContain("stale", "private");
        assertThat(ContinuationPayload.forSuspension(history).toString()).doesNotContain("live", "stale", "private");
        var oversized = results(new ToolResponse(call.id(), call.name(),
                "{\"status\":\"SUCCEEDED\",\"untrustedScriptOutput\":\"" + "€".repeat(3000) + "\"}"));
        assertThat(InferenceHistory.resumedScript(oversized.getResults().get(0), () -> true)).isNull();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void scopeWithdrawnBeforeFirstPromptStripsTheOriginalLookupFromBothTransports(boolean thinking) {
        var callback = call("pending", "mcpLookup_fixture");
        var batch = results(new ToolResponse(callback.id(), callback.name(),
                "{\"status\":\"SUCCEEDED\",\"untrustedPublicLookupText\":\"revoked result\"}"));
        var history = new ArrayList<Message>(List.of(new UserMessage("request"), envelope(callback), batch));
        var binding = InferenceHistory.resumedLookup(batch.getResults().get(0), () -> false);
        var inference = new InferenceHistory(history, binding);
        inference.onResume(() -> null);
        var messages = inference.prompt(thinking ? THINKING : STANDARD, false, false).getInstructions();
        assertThat(messages.toString()).contains("pending", "MATERIAL_UNAVAILABLE")
                .doesNotContain("SUCCEEDED", "revoked result", "private");
        assertThat(history.toString()).doesNotContain("revoked result");
    }

    @Test
    void reasoningResumeRetainsOrdinaryTurnsAndProjectsEachSuspendedExchangeOnlyOnce() {
        List<Message> prefix = List.of(new UserMessage("same"), new AssistantMessage("first reply"),
                new UserMessage("same"), new AssistantMessage("second reply"), new UserMessage("same"));
        var history = new ArrayList<>(prefix);
        history.add(envelope(call("read", "searchKnowledge")));
        history.add(results(new ToolResponse("read", "searchKnowledge", ContinuationPayload.MATERIAL_UNAVAILABLE)));
        history.add(envelope(call("ask", "askUser"), call("later", "sendNotification")));
        history.add(results(new ToolResponse("ask", "askUser", "{\"status\":\"ANSWERED\",\"answer\":\"private\"}"),
                new ToolResponse("later", "sendNotification", "{\"status\":\"NOT_EXECUTED\"}")));
        var inference = new InferenceHistory(history);
        var admitted = UserMessage.builder().metadata(Map.of(ContinuationPayload.REFERENCE, InferenceHistory.HUMAN_ANSWER))
                .text("admitted answer").build();
        var reads = new AtomicInteger();
        inference.onResume(() -> {
            reads.incrementAndGet();
            return admitted;
        });

        var reset = inference.prompt(THINKING, false, false).getInstructions();
        assertThat(reset).startsWith(prefix.toArray(Message[]::new)).hasSize(prefix.size() + 2);
        assertThat(reset.get(prefix.size())).isSameAs(admitted);
        var receipt = reset.get(prefix.size() + 1);
        assertThat(receipt.getMetadata()).containsEntry(ContinuationPayload.REFERENCE, InferenceHistory.OUTCOMES);
        assertThat(receipt.getText()).contains("fresh authorized read-only queries", "Never replay a batch")
                .doesNotContain("Do not retry, repeat or dispatch these calls");
        assertThat(receipt.getText()).containsSubsequence("read", "MATERIAL_UNAVAILABLE", "ask", "ANSWERED", "later", "NOT_EXECUTED")
                .doesNotContain("private");
        var retry = inference.prompt(THINKING, true, false).getInstructions();
        assertThat(retry).startsWith(reset.toArray(Message[]::new)).hasSize(reset.size() + 1);
        assertThat(reads.get()).isOne();

        inference.accept(AssistantMessage.builder().reasoning(ReasoningPart.of("fresh reasoning")).build());
        var fresh = inference.assistant("fresh", List.of(call("new", "readSiteRecord")));
        var response = results(new ToolResponse("new", "readSiteRecord", "current"));
        history.add(fresh);
        history.add(response);
        assertThat(inference.prompt(THINKING, false, false).getInstructions())
                .startsWith(reset.toArray(Message[]::new)).endsWith(fresh, response).hasSize(reset.size() + 2);
        assertThat(fresh.getReasoning()).extracting(ReasoningPart::text).containsExactly("fresh reasoning");
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void withdrawalKeepsOnlyAuthorizedEarlierRepliesAndScrubsTheInternalPair(boolean thinking) {
        var options = thinking ? THINKING : STANDARD;
        var old = new UserMessage("previous");
        var reply = new AssistantMessage("ordinary");
        var current = new UserMessage("current");
        var history = new ArrayList<Message>(List.of(old, reply, current));
        var inference = new InferenceHistory(history);
        inference.prompt(options, false, false);
        history.add(new AssistantMessage("copied draft"));
        history.add(envelope(call("read", "searchKnowledge")));
        var unavailable = results(new ToolResponse("read", "searchKnowledge", ContinuationPayload.MATERIAL_UNAVAILABLE));
        history.add(unavailable);

        var retry = inference.prompt(options, true, false).getInstructions();
        assertThat(retry).startsWith(old, reply, current);
        assertThat(history).startsWith(old, reply, current).hasSize(5);
        var scrubbed = (AssistantMessage) history.get(3);
        assertThat(scrubbed.getText()).isNullOrEmpty();
        assertThat(scrubbed.getReasoning()).isEmpty();
        assertThat(scrubbed.getToolCalls()).containsExactly(new AssistantMessage.ToolCall("read", "function", "searchKnowledge", "{}"));
        assertThat(history.get(4)).isSameAs(unavailable);
        if (thinking) {
            assertThat(retry).hasSize(5);
            assertThat(retry.get(3).getText()).contains("MATERIAL_UNAVAILABLE");
        } else {
            assertThat(retry).hasSize(6).containsSequence(scrubbed, unavailable);
        }
    }

    @Test
    void catalogResetDoesNotRestoreRemovedHistoryOrTrustEquivalentDraftsAndPrivateParts() {
        var old = new UserMessage("previous");
        var reply = new AssistantMessage("ordinary");
        var removed = new AssistantMessage("revoked");
        var privateReply = AssistantMessage.builder().content("private copy").reasoning(ReasoningPart.of("private")).build();
        var reference = new AssistantMessage("reference material");
        reference.getMetadata().put(ContinuationPayload.REFERENCE, "source");
        var current = new UserMessage("current");
        var history = new ArrayList<Message>(List.of(old, reply, removed, privateReply, reference, current,
                new AssistantMessage("pending draft")));
        var inference = new InferenceHistory(history);
        history.remove(removed);
        history.add(new AssistantMessage("ordinary"));
        assertThat(inference.prompt(THINKING, false, true).getInstructions()).containsExactly(old, reply, current);
        assertThat(inference.prompt(THINKING, true, true).getInstructions()).startsWith(old, reply, current).hasSize(4);
        assertThat(history).containsExactly(old, reply, current);
    }

    private static AssistantMessage.ToolCall call(String id, String name) {
        return new AssistantMessage.ToolCall(id, "function", name, "{\"body\":\"private\"}");
    }

    private static AssistantMessage envelope(AssistantMessage.ToolCall... calls) {
        return AssistantMessage.builder().content("private draft").reasoning(ReasoningPart.of("private reasoning"))
                .toolCalls(List.of(calls)).build();
    }

    private static ToolResponseMessage results(ToolResponse... responses) {
        return ToolResponseMessage.builder().responses(List.of(responses)).build();
    }
}
