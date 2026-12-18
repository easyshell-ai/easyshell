package com.easyshell.server.ai.controller;

import com.easyshell.server.ai.controller.ScriptAiController.Result;
import com.easyshell.server.ai.controller.ScriptAiController.ScriptGenerateRequest;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.Set;

/** The model sees one immutable, filtered JSON message, never user-supplied system instructions. */
record ScriptGeneration(String message, boolean modification) {
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private static final Set<String> TYPES = Set.of("bash", "shell", "sh", "python");
    private static final Set<String> SYSTEMS = Set.of("ubuntu", "centos", "debian", "rhel", "alpine", "generic");

    static ScriptGeneration prepare(ScriptGenerateRequest request, SensitiveDataFilter filter) {
        String type = Objects.requireNonNullElse(request.getScriptType(), "bash");
        String os = Objects.requireNonNullElse(request.getOs(), "generic");
        String language = Objects.requireNonNullElse(request.getLanguage(), "en-US");
        if (!TYPES.contains(type) || !SYSTEMS.contains(os) || !language.matches("[a-z]{2}(?:-[A-Z]{2})?")) {
            throw invalid();
        }
        String prompt = required(request.getPrompt(), 20_000);
        var filtered = filter.evidence(prompt);
        if (!filtered.retained()) throw invalid();
        var data = JSON.createObjectNode().put("os", os).put("scriptType", type).put("language", language)
                .put("prompt", required(filtered.text(), 20_000));
        String source = request.getExistingScript();
        if (source != null && source.length() > 20_000) throw invalid();
        boolean modification = source != null && !source.isBlank();
        if (modification) data.put("existingScript", script(source, filter));
        return new ScriptGeneration(data.toString(), modification);
    }

    Result parse(String answer, SensitiveDataFilter filter) {
        JsonNode root;
        try {
            root = JSON.readTree(answer);
        } catch (JsonProcessingException malformed) {
            throw invalid();
        }
        if (!root.isObject() || root.size() != 4) throw invalid();
        String name = safeText(root.path("name").textValue(), 128, filter);
        String description = safeText(root.path("description").textValue(), 512, filter);
        String content = script(root.path("content").textValue(), filter);
        String summary = root.path("summary").textValue();
        if (modification) summary = safeText(summary, 2000, filter);
        else if (!"".equals(summary)) throw invalid();
        return new Result(name, description, content, summary);
    }

    private static String required(String value, int limit) {
        if (value == null || value.length() > limit || value.isBlank() || value.indexOf('\0') >= 0
                || !StandardCharsets.UTF_8.newEncoder().canEncode(value)) throw invalid();
        return value;
    }

    private static String safeText(String value, int limit, SensitiveDataFilter filter) {
        var checked = filter.evidence(required(value, limit));
        if (!checked.retained() || !value.equals(checked.text())) throw invalid();
        return value;
    }

    private static String script(String value, SensitiveDataFilter filter) {
        var checked = filter.textEvidence(required(value, 20_000));
        if (!checked.retained() || !value.equals(checked.text())) throw invalid();
        return value;
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("Invalid script generation data");
    }
}
