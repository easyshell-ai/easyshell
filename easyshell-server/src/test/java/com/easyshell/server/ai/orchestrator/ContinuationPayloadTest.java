package com.easyshell.server.ai.orchestrator;

import com.easyshell.server.ai.resource.ResourceScope;
import com.easyshell.server.ai.resource.ResourceType;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class ContinuationPayloadTest {
    private final ObjectMapper json = new ObjectMapper();

    private ContinuationPayload payload(AiToolContext context) {
        return new ContinuationPayload(ContinuationPayload.CURRENT_VERSION, "ip", "BUILD", "expert",
                "provider", "model", true, "EXECUTE", ContinuationPayload.scope(context.scope()),
                ContinuationPayload.messages(List.of(
                        new SystemMessage("system"),
                        new UserMessage("question"),
                        AssistantMessage.builder().content("thinking")
                                .toolCalls(List.of(new AssistantMessage.ToolCall("call-1", "function",
                                        "askUser", "{\"question\":\"q\"}"))).build(),
                        ToolResponseMessage.builder().responses(List.of(
                                new ToolResponseMessage.ToolResponse("call-1", "askUser",
                                        "{\"status\":\"ANSWERED\"}"))).build())),
                List.of(new ContinuationPayload.ToolCallPayload("call-1", "function", "askUser", "{}")),
                List.of(new ContinuationPayload.ToolResponsePayload("call-1", "askUser", "{}")),
                "call-1",
                List.of(new ContinuationPayload.ToolCallPayload("call-2", "function", "listHosts", "{}")),
                new ContinuationPayload.LoopPayload(3, 1, 2, "answer"),
                new ContinuationPayload.GuardPayload(Map.of("k", 2), List.of("k")), null, null, -1,
                "ext_" + "a".repeat(40), "kb_system_platform");
    }

    @Test void serializesMessagesWithoutSpringAiObjectsAndRoundTrips() throws Exception {
        var context = new AiToolContext(1L, "ip", "chat_1", new AiToolContext.Global());
        ContinuationPayload original = payload(context);
        String encoded = json.writeValueAsString(original);
        ContinuationPayload decoded = json.readValue(encoded, ContinuationPayload.class);
        assertThat(encoded).doesNotContain("pendingInvocationId");
        assertThat(decoded.pendingInvocationId()).isNull();
        assertThat(decoded.selectedMcpId()).isEqualTo(original.selectedMcpId());
        assertThat(decoded.selectedKnowledgeBaseId()).isEqualTo(original.selectedKnowledgeBaseId());

        assertThat(decoded.messages()).extracting(ContinuationPayload.MessagePayload::role)
                .containsExactly("system", "user", "assistant", "tool");
        assertThat(decoded.messages().get(2).toolCalls()).extracting(ContinuationPayload.ToolCallPayload::name)
                .containsExactly("askUser");
        assertThat(decoded.messages().get(3).toolResponses()).extracting(ContinuationPayload.ToolResponsePayload::id)
                .containsExactly("call-1");
        assertThat(decoded.remainingCalls()).extracting(ContinuationPayload.ToolCallPayload::name)
                .containsExactly("listHosts");
        assertThat(decoded.loop().iteration()).isEqualTo(3);
        assertThat(decoded.toolContext("chat_1", 1L).scope()).isInstanceOf(AiToolContext.Global.class);
    }

    @Test void storedApplicationIdentityIsIndependentOfTheProviderId() throws Exception {
        var original = payload(new AiToolContext(1L, "ip", "chat_1", new AiToolContext.Global()));
        var document = (com.fasterxml.jackson.databind.node.ObjectNode) json.valueToTree(original);
        document.put("pendingInvocationId", "stream-invocation");
        var decoded = json.treeToValue(document, ContinuationPayload.class);
        assertThat(decoded.pendingInvocationId()).isEqualTo("stream-invocation");
        assertThat(decoded.pendingToolCallId()).isEqualTo("call-1");
        assertThat(json.readTree(json.writeValueAsString(decoded)).path("pendingInvocationId").asText())
                .isEqualTo("stream-invocation");
    }

    @Test void boundResourceScopeSurvivesTheRoundTrip() throws Exception {
        var scope = new ResourceScope("resource-agent", ResourceType.CLUSTER, "cluster-1", 0L, 1L, "ip",
                List.of(new ResourceScope.HostTarget("host-1", 7L)), 4L);
        var context = new AiToolContext(1L, "ip", "chat_1", new AiToolContext.Resource(scope));
        ContinuationPayload decoded = json.readValue(json.writeValueAsString(payload(context)),
                ContinuationPayload.class);

        var restored = decoded.toolContext("chat_1", 1L).scope();
        assertThat(restored).isInstanceOf(AiToolContext.Resource.class);
        assertThat(((AiToolContext.Resource) restored).value()).isEqualTo(scope);
    }

    @Test void attachmentIdentityIsStoredButBytesAreNot() {
        UserMessage message = UserMessage.builder().text("see image")
                .metadata(Map.of("attachmentMessageId", 42L)).build();
        var stored = ContinuationPayload.message(message);

        assertThat(stored.attachmentMessageId()).isEqualTo(42L);
        assertThat(stored.text()).isEqualTo("see image");
    }

    @Test void suspensionStoresAdmittedKeysAndOmitsReconstructibleMaterial() throws Exception {
        var user = UserMessage.builder().text("PRIVATE query")
                .metadata(Map.of(ContinuationPayload.USER_MESSAGE_ID, 8L, "attachmentMessageId", 8L)).build();
        var checkpoint = UserMessage.builder().text("PRIVATE summary")
                .metadata(Map.of(ContinuationPayload.REFERENCE, ContinuationPayload.CHECKPOINT)).build();
        var frozen = ContinuationPayload.forSuspension(List.of(checkpoint, new AssistantMessage("PRIVATE reply"), user));
        var wire = json.writeValueAsString(frozen);
        assertThat(wire).doesNotContain("PRIVATE");
        var saved = json.readValue(wire, ContinuationPayload.MessagePayload[].class);
        assertThat(saved).singleElement().satisfies(message -> {
            assertThat(message.userMessageId()).isEqualTo(8L);
            assertThat(message.attachmentMessageId()).isEqualTo(8L);
        });
    }
}
