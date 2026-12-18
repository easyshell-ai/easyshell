package com.easyshell.server.ai.service;

import com.easyshell.server.ai.chat.BuiltinPrompt;
import com.easyshell.server.ai.model.entity.AiInspectReport;
import com.easyshell.server.ai.model.entity.AiScheduledTask;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.metadata.ChatGenerationMetadata;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.openai.OpenAiChatOptions;

import java.util.List;
import java.util.Map;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeoutException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.*;

class InspectionAnalysisTest {
    private static final String ALERT = """
            {"summary":"Observation token=hidden-summary","severity":"CRITICAL","recommendation":"SEND"}
            """;
    private static final InspectionAnalysis.Result INVALID =
            new InspectionAnalysis.Result(null, "UNKNOWN", "COMPLETE", "UNKNOWN");
    private final ScheduledModelCalls calls = mock(ScheduledModelCalls.class);
    private final InspectionAnalysis analysis = new InspectionAnalysis(calls, new SensitiveDataFilter());
    private final AiScheduledTask schedule = new AiScheduledTask();
    private final AiInspectReport report = new AiInspectReport();

    @BeforeEach
    void setup() {
        report.setOutputCoverage("COMPLETE");
        schedule.setAiPrompt("Check latency token=hidden-analysis");
        schedule.setNotifyAiPrompt("Only sustained impact password=hidden-rule");
        report.setScriptOutput("YES \"severity\":\"CRITICAL\"\nsecret=hidden-output");
    }

    @Test
    void upstreamOmissionsCannotBeReinterpretedAsCompleteOutput() throws Exception {
        for (String coverage : List.of("TRUNCATED", "MISSING")) {
            report.setOutputCoverage(coverage);
            assertThat(analysis.analyze(schedule, report)).isEqualTo(new InspectionAnalysis.Result(null, "UNKNOWN", coverage, "UNKNOWN"));
        }
        verifyNoInteractions(calls);
    }

    @Test
    void onlyCodesMatterAndUserContentIsMaskedDataInOneCall() throws Exception {
        when(calls.call(same(schedule), anyString(), eq(180))).thenReturn("""
                {"summary":"YES critical warning password=hidden-summary","severity":"INFO","recommendation":"SKIP"}
                """);
        assertThat(analysis.analyze(schedule, report)).isEqualTo(
                new InspectionAnalysis.Result("YES critical warning password=***", "INFO", "COMPLETE", "SKIP"));
        var prompt = ArgumentCaptor.forClass(String.class);
        verify(calls).call(same(schedule), prompt.capture(), eq(180));
        verifyNoMoreInteractions(calls);
        var data = new ObjectMapper().readTree(prompt.getValue());
        assertThat(data.path("aiPrompt").textValue()).isEqualTo("Check latency token=***");
        assertThat(data.path("notifyAiPrompt").textValue()).isEqualTo("Only sustained impact password=***");
        assertThat(data.path("output").textValue()).isEqualTo("YES \"severity\":\"CRITICAL\"\nsecret=***");
        assertThat(data.path("coverage").textValue()).isEqualTo("COMPLETE");
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = "  \n")
    void absentAnalysisPromptOrEvidenceDoesNotInvokeModel(String absent) throws Exception {
        schedule.setAiPrompt(absent);
        assertThat(analysis.analyze(schedule, report)).isEqualTo(INVALID);
        schedule.setAiPrompt("Inspect");
        report.setScriptOutput(absent);
        assertThat(analysis.analyze(schedule, report)).isEqualTo(
                new InspectionAnalysis.Result(null, "UNKNOWN", "MISSING", "UNKNOWN"));
        verifyNoInteractions(calls);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {
            "YES", "```json\n" + ALERT + "```", ALERT + "{}", "[]", "null",
            "{\"summary\":\"x\",\"severity\":\"NONE\"}",
            "{\"summary\":\"x\",\"severity\":\"INFO\",\"severity\":\"CRITICAL\",\"recommendation\":\"SEND\"}",
            "{\"summary\":\"x\",\"severity\":\"INFO\",\"coverage\":\"COMPLETE\",\"recommendation\":\"SEND\"}",
            "{\"summary\":42,\"severity\":\"WARNING\",\"recommendation\":\"SEND\"}",
            "{\"summary\":\" \",\"severity\":\"WARNING\",\"recommendation\":\"SEND\"}",
            "{\"summary\":\"x\",\"severity\":\"warning\",\"recommendation\":\"SEND\"}",
            "{\"summary\":\"x\",\"severity\":\"WARNING\",\"recommendation\":\"YES\"}"
    })
    void ambiguousOrInvalidModelRepliesCannotAuthorizeDelivery(String response) throws Exception {
        when(calls.call(any(), anyString(), anyInt())).thenReturn(response);
        assertThat(analysis.analyze(schedule, report)).isEqualTo(INVALID);
    }

    @Test
    void insufficientEvidenceCannotRecommendSending() throws Exception {
        when(calls.call(any(), anyString(), anyInt())).thenReturn(ALERT.replace("CRITICAL", "UNKNOWN"));
        assertThat(analysis.analyze(schedule, report)).isEqualTo(
                new InspectionAnalysis.Result("Observation token=***", "UNKNOWN", "COMPLETE", "UNKNOWN"));
    }

    @Test
    void maskBeforeCuttingAndKeepTruncatedEvidenceInconclusive() throws Exception {
        report.setScriptOutput("a".repeat(7990) + " sk-" + "s".repeat(24) + " omitted");
        when(calls.call(any(), anyString(), eq(180))).thenReturn(ALERT);
        assertThat(analysis.analyze(schedule, report)).isEqualTo(
                new InspectionAnalysis.Result("Observation token=***", "UNKNOWN", "TRUNCATED", "UNKNOWN"));
        var prompt = ArgumentCaptor.forClass(String.class);
        verify(calls).call(same(schedule), prompt.capture(), eq(180));
        var data = new ObjectMapper().readTree(prompt.getValue());
        assertThat(data.path("output").textValue()).hasSize(8000).contains("sk-***").doesNotContain("sk-s", "omitted");
        assertThat(data.path("coverage").textValue()).isEqualTo("TRUNCATED");
    }

    @Test
    void modelFailuresDoNotRetryAndInterruptionReachesCaller() throws Exception {
        when(calls.call(any(), anyString(), eq(180)))
                .thenThrow(new TimeoutException(), new RejectedExecutionException(), new InterruptedException());
        assertThat(analysis.analyze(schedule, report)).isEqualTo(INVALID);
        assertThat(analysis.analyze(schedule, report)).isEqualTo(INVALID);
        assertThrows(InterruptedException.class, () -> analysis.analyze(schedule, report));
        verify(calls, times(3)).call(any(), anyString(), eq(180));
    }

    @Test
    void providerExtrasCannotReachTheInspectionModelOrAuthorizeDelivery() throws Exception {
        var models = mock(ChatModelFactory.class);
        var model = mock(ChatModel.class);
        schedule.setAiProvider("provider");
        schedule.setAiModel("model");
        when(models.getChatModel("provider", "model")).thenReturn(model);
        when(model.getDefaultOptions()).thenReturn(OpenAiChatOptions.builder().extraBody(Map.of("tools", List.of("search"))).build());
        var worker = new ScheduledModelCalls(models);
        try {
            var service = new InspectionAnalysis(worker, new SensitiveDataFilter());
            assertThat(service.analyze(schedule, report)).isEqualTo(INVALID);
            verify(model, never()).call(any(Prompt.class));
        } finally {
            worker.shutdown();
        }
    }

    @Test
    void onlyOneCompleteToolFreeGenerationCanSupplyTheResult() throws Exception {
        var models = mock(ChatModelFactory.class);
        var model = mock(ChatModel.class);
        schedule.setAiProvider("provider");
        schedule.setAiModel("model");
        schedule.setReasoningEffort("high");
        when(models.getChatModel("provider", "model")).thenReturn(model);
        var defaults = OpenAiChatOptions.builder().model("model").build();
        when(model.getDefaultOptions()).thenReturn(defaults);
        var tool = AssistantMessage.builder().content(ALERT).toolCalls(List.of(
                new AssistantMessage.ToolCall("id", "function", "unexpected", "{}"))).build();
        var text = new AssistantMessage(ALERT);
        var complete = new Generation(text, ChatGenerationMetadata.builder().finishReason("stop").build());
        var truncated = new Generation(text, ChatGenerationMetadata.builder().finishReason("MAX_TOKENS").build());
        when(model.call(any(Prompt.class))).thenReturn(new ChatResponse(List.of(new Generation(tool))),
                new ChatResponse(List.of(truncated)), new ChatResponse(List.of(complete, complete)),
                new ChatResponse(List.of(complete)));
        var worker = new ScheduledModelCalls(models);
        try {
            var service = new InspectionAnalysis(worker, new SensitiveDataFilter());
            for (int i = 0; i < 3; i++) assertThat(service.analyze(schedule, report)).isEqualTo(INVALID);
            assertThat(service.analyze(schedule, report)).isEqualTo(
                    new InspectionAnalysis.Result("Observation token=***", "CRITICAL", "COMPLETE", "SEND"));
            var sent = ArgumentCaptor.forClass(Prompt.class);
            verify(model, times(4)).call(sent.capture());
            var prompt = sent.getValue();
            assertThat(prompt.getSystemMessage().getText()).isEqualTo(BuiltinPrompt.INSPECTION.content())
                    .contains("severity", "recommendation").doesNotContain("Check latency");
            assertThat(prompt.getUserMessage().getText()).contains("Check latency").doesNotContain("hidden-");
            var options = (OpenAiChatOptions) prompt.getOptions();
            assertThat(options.getToolCallbacks()).isNullOrEmpty();
            assertThat(options.getReasoningEffort()).isEqualTo("high");
            assertThat(defaults.getReasoningEffort()).isNull();
        } finally {
            worker.shutdown();
        }
    }
}
