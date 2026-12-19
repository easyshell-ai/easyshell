package com.easyshell.server.ai.orchestrator;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.part.StreamingPartIndexer;
import org.springframework.ai.chat.messages.part.ToolCallPart;
import org.springframework.ai.chat.metadata.ChatGenerationMetadata;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("ToolCallAccumulator")
class ToolCallAccumulatorTest {

    private ToolCallAccumulator accumulator;

    @BeforeEach
    void setUp() {
        accumulator = new ToolCallAccumulator();
    }

    @Test
    void singleCompleteToolCall() {
        var tc = new AssistantMessage.ToolCall("call_1", "function", "listHosts", "{\"page\":1}");
        accumulator.accumulate(List.of(tc));

        List<AssistantMessage.ToolCall> completed = accumulator.getCompleted();
        assertThat(completed).hasSize(1);
        assertThat(completed.get(0).id()).isEqualTo("call_1");
        assertThat(completed.get(0).name()).isEqualTo("listHosts");
        assertThat(completed.get(0).arguments()).isEqualTo("{\"page\":1}");
    }

    @Test
    void multiChunkArgumentAccumulation() {
        accumulator.accumulate(List.of(
                new AssistantMessage.ToolCall("call_1", "function", "executeScript", "{\"scr")
        ));
        accumulator.accumulate(List.of(
                new AssistantMessage.ToolCall("call_1", "function", "", "ipt\":\"ls")
        ));
        accumulator.accumulate(List.of(
                new AssistantMessage.ToolCall("call_1", "function", "", " -la\"}")
        ));

        List<AssistantMessage.ToolCall> completed = accumulator.getCompleted();
        assertThat(completed).hasSize(1);
        assertThat(completed.get(0).name()).isEqualTo("executeScript");
        assertThat(completed.get(0).arguments()).isEqualTo("{\"script\":\"ls -la\"}");
    }

    @Test
    void multipleParallelToolCalls() {
        accumulator.accumulate(List.of(
                new AssistantMessage.ToolCall("call_1", "function", "listHosts", "{\"all\":true}"),
                new AssistantMessage.ToolCall("call_2", "function", "monitoring", "{\"type\":\"cpu\"}")
        ));

        List<AssistantMessage.ToolCall> completed = accumulator.getCompleted();
        assertThat(completed).hasSize(2);
        assertThat(completed.get(0).id()).isEqualTo("call_1");
        assertThat(completed.get(1).id()).isEqualTo("call_2");
    }

    @Test
    void onlyGenerationMetadataCanConfirmCallsAndResetCannotReuseIt() {
        var call = new AssistantMessage.ToolCall("first", "function", "read", "{}");
        var message = AssistantMessage.builder().content("").toolCalls(List.of(call))
                .properties(java.util.Map.of("finishReason", "tool_calls")).build();
        var chunk = new ChatResponse(List.of(new Generation(message)),
                ChatResponseMetadata.builder().keyValue("done", true).build());
        accumulator.observe(chunk, null);
        accumulator.accumulate(message.getToolCalls());
        assertThat(accumulator.finish().invalid()).isTrue();

        var finish = ChatGenerationMetadata.builder().finishReason("tool_use").build();
        accumulator.observe(new ChatResponse(List.of(new Generation(new AssistantMessage(""), finish))), null);
        assertThat(accumulator.finish().invalid()).isFalse();
        accumulator.reset();
        accumulator.accumulate(List.of(call));
        assertThat(accumulator.finish().invalid()).isTrue();
    }

    @Test
    void aDifferentResponseCannotSupplyTheMissingFinish() {
        var call = new AssistantMessage.ToolCall("first", "function", "read", "{}");
        var message = AssistantMessage.builder().content("").toolCalls(List.of(call)).build();
        accumulator.observe(new ChatResponse(List.of(new Generation(message)),
                ChatResponseMetadata.builder().id("first-response").build()), null);
        accumulator.accumulate(message.getToolCalls());
        var finish = ChatGenerationMetadata.builder().finishReason("tool_calls").build();
        accumulator.observe(new ChatResponse(List.of(new Generation(new AssistantMessage(""), finish)),
                ChatResponseMetadata.builder().id("different-response").build()), null);
        assertThat(accumulator.finish().invalid()).isTrue();
    }

    @Test
    void springPartialToolDeltaAfterFinishInvalidatesTheEarlierCompleteCall() {
        var call = new AssistantMessage.ToolCall("first", "function", "read", "{}");
        accumulator.accumulate(List.of(call));
        var finish = ChatGenerationMetadata.builder().finishReason("tool_calls").build();
        accumulator.observe(new ChatResponse(List.of(new Generation(new AssistantMessage(""), finish))), null);
        var delta = new StreamingPartIndexer().stampToolCallDelta(ToolCallPart.of(call));
        var late = AssistantMessage.builder().part(delta).build();
        assertThat(late.hasToolCalls()).isFalse();
        accumulator.observe(new ChatResponse(List.of(new Generation(late))), null);
        assertThat(accumulator.finish().invalid()).isTrue();
    }

    @Test
    void resetClearsState() {
        accumulator.accumulate(List.of(
                new AssistantMessage.ToolCall("call_1", "function", "listHosts", "{}")
        ));
        assertThat(accumulator.getCompleted()).hasSize(1);

        accumulator.reset();
        assertThat(accumulator.getCompleted()).isEmpty();
    }

    @Test
    void nullInput_noEffect() {
        accumulator.accumulate(null);
        assertThat(accumulator.getCompleted()).isEmpty();
    }

    @Test
    void emptyIdChunks_skipped() {
        accumulator.accumulate(List.of(
                new AssistantMessage.ToolCall("", "function", "tool", "{}")
        ));
        assertThat(accumulator.getCompleted()).isEmpty();
    }

    @Test
    void nullIdChunks_skipped() {
        accumulator.accumulate(List.of(
                new AssistantMessage.ToolCall(null, "function", "tool", "{}")
        ));
        assertThat(accumulator.getCompleted()).isEmpty();
    }

    @Test
    void toolCallWithoutName_notInCompleted() {
        accumulator.accumulate(List.of(
                new AssistantMessage.ToolCall("call_1", "function", null, "{}")
        ));
        assertThat(accumulator.getCompleted()).isEmpty();
    }

    @Test
    void toolCallWithEmptyName_notInCompleted() {
        accumulator.accumulate(List.of(
                new AssistantMessage.ToolCall("call_1", "function", "", "{}")
        ));
        assertThat(accumulator.getCompleted()).isEmpty();
    }

    @Test
    void laterChunkUpdatesName() {
        accumulator.accumulate(List.of(
                new AssistantMessage.ToolCall("call_1", "function", "", "{\"a\":")
        ));
        accumulator.accumulate(List.of(
                new AssistantMessage.ToolCall("call_1", "function", "myTool", "1}")
        ));

        List<AssistantMessage.ToolCall> completed = accumulator.getCompleted();
        assertThat(completed).hasSize(1);
        assertThat(completed.get(0).name()).isEqualTo("myTool");
        assertThat(completed.get(0).arguments()).isEqualTo("{\"a\":1}");
    }
}
