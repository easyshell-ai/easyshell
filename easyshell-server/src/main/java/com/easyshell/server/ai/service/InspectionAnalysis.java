package com.easyshell.server.ai.service;

import com.easyshell.server.ai.model.entity.AiInspectReport;
import com.easyshell.server.ai.model.entity.AiScheduledTask;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeoutException;

@Slf4j
@RequiredArgsConstructor
final class InspectionAnalysis {
    private static final int OUTPUT_LIMIT = 8000;
    private static final Set<String> SEVERITIES = Set.of("NONE", "INFO", "WARNING", "CRITICAL", "UNKNOWN");
    private static final Set<String> RECOMMENDATIONS = Set.of("SEND", "SKIP", "UNKNOWN");
    private static final ObjectMapper JSON = new ObjectMapper().enable(
            DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY, DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    private final ScheduledModelCalls models;
    private final SensitiveDataFilter filter;

    record Result(String summary, String severity, String coverage, String recommendation) {
        private static Result unknown(String coverage) {
            return new Result(null, "UNKNOWN", coverage, "UNKNOWN");
        }
    }

    private record Input(String aiPrompt, String notifyAiPrompt, String coverage, String output) {}

    Result analyze(AiScheduledTask schedule, AiInspectReport report) throws InterruptedException {
        String output = report.getScriptOutput();
        if ("TRUNCATED".equals(report.getOutputCoverage())) return Result.unknown("TRUNCATED");
        if (!"COMPLETE".equals(report.getOutputCoverage())) return Result.unknown("MISSING");
        if (output == null || output.isBlank()) return Result.unknown("MISSING");
        String coverage = output.length() > OUTPUT_LIMIT ? "TRUNCATED" : "COMPLETE";
        if (schedule.getAiPrompt() == null || schedule.getAiPrompt().isBlank()) return Result.unknown(coverage);
        try {
            var evidence = filter.evidence(output);
            if (!evidence.retained()) return Result.unknown("MISSING");
            String masked = evidence.text();
            if (masked.length() > OUTPUT_LIMIT) {
                coverage = "TRUNCATED";
                int end = Character.isHighSurrogate(masked.charAt(OUTPUT_LIMIT - 1)) ? OUTPUT_LIMIT - 1 : OUTPUT_LIMIT;
                masked = masked.substring(0, end);
            }
            String prompt = JSON.writeValueAsString(new Input(filter.filter(schedule.getAiPrompt()),
                    filter.filter(schedule.getNotifyAiPrompt()), coverage, masked));
            return parse(models.call(schedule, prompt, 180), coverage);
        } catch (CancellationException cancelled) {
            throw cancelled;
        } catch (JsonProcessingException | ExecutionException | TimeoutException | RuntimeException failure) {
            log.warn("SCHEDULE_ANALYSIS_FAILED report={} error={}", report.getId(), failure.getClass().getSimpleName());
            return Result.unknown(coverage);
        }
    }

    private Result parse(String response, String coverage) throws JsonProcessingException {
        if (response == null || response.isBlank()) return Result.unknown(coverage);
        var value = JSON.readTree(response);
        if (!value.isObject() || value.size() != 3) return Result.unknown(coverage);
        String summary = value.path("summary").textValue();
        String severity = value.path("severity").textValue();
        String recommendation = value.path("recommendation").textValue();
        if (summary == null || summary.isBlank() || severity == null || !SEVERITIES.contains(severity)
                || recommendation == null || !RECOMMENDATIONS.contains(recommendation)) {
            return Result.unknown(coverage);
        }
        if (!"COMPLETE".equals(coverage) || "UNKNOWN".equals(severity)) {
            return new Result(filter.filter(summary), "UNKNOWN", coverage, "UNKNOWN");
        }
        return new Result(filter.filter(summary), severity, coverage, recommendation);
    }
}
