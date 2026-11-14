package com.easyshell.server.ai.orchestrator;

import com.easyshell.server.ai.tool.WorkflowDraftTool;
import com.easyshell.server.workflow.service.WorkflowDraftApplicationService.Status;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.Getter;
import org.springframework.ai.tool.ToolCallback;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Small immutable projection. Only actual trusted callback results may enter a live run. */
@Getter
@JsonInclude(JsonInclude.Include.NON_NULL)
public final class TrustedWorkflowDraftResult {
    public static final int MAX_RESULTS = 128;
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
    private static final Set<String> NAMES = Set.of("createWorkflowDraft", "readWorkflow",
            "validateWorkflowDefinition", "saveWorkflowDraft");
    private final int schemaVersion = 1;
    private final String callId;
    private final String toolName;
    private final Result result;
    @com.fasterxml.jackson.annotation.JsonIgnore
    private final boolean invocationResult;

    private TrustedWorkflowDraftResult(String callId, String toolName, Result result, boolean invocationResult) {
        this.callId = callId;
        this.toolName = toolName;
        this.result = result;
        this.invocationResult = invocationResult;
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ResourceRef(String type, String id, String versionId) { }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Result(Status status, String code, ResourceRef resourceRef, Long draftId,
                         Integer baseVersion, String definitionSha256, Boolean validationValid) { }

    /** Invoke only with the selected callback and its actual, complete return value, before truncation. */
    public static TrustedWorkflowDraftResult fromInvocation(ToolCallback callback, String fullResult, String callId) {
        if (!WorkflowDraftTool.isTrustedCallback(callback) || !validCallId(callId)) return null;
        String name = callback.getToolDefinition().name();
        try {
            JsonNode root = tree(fullResult);
            if (root == null || !root.isObject()) return null;
            return project(callId, name, root, false);
        } catch (Exception invalid) {
            return null;
        }
    }

    private static TrustedWorkflowDraftResult project(String callId, String name, JsonNode root, boolean stored) {
        if (!validCallId(callId) || name == null || !NAMES.contains(name)) return null;
        String statusText = text(root.get("status"));
        Status status;
        try { status = Status.valueOf(statusText == null ? "" : statusText); }
        catch (IllegalArgumentException invalid) { return null; }
        String code = text(root.get("code"));
        if (code == null || !code.matches("WORKFLOW_[A-Z0-9_]{1,96}")) return null;
        ResourceRef ref = null;
        Long draftId = null;
        Integer baseVersion = null;
        String hash = null;
        Boolean validationValid = null;
        JsonNode resource = root.get("resourceRef");
        if (status == Status.SUCCEEDED) {
            if ("validateWorkflowDefinition".equals(name)) {
                if (!absent(resource)) return null;
                JsonNode valid = stored ? root.get("validationValid") : root.path("data").get("valid");
                if (valid == null || !valid.isBoolean()) return null;
                validationValid = valid.booleanValue();
            } else {
                if (resource == null || !resource.isObject()
                        || !"workflow".equals(text(resource.get("type")))) return null;
                String id = text(resource.get("id"));
                String versionId = absent(resource.get("versionId")) ? null : text(resource.get("versionId"));
                if (!positiveId(id) || (!absent(resource.get("versionId")) && !positiveId(versionId))) return null;
                ref = new ResourceRef("workflow", id, versionId);
                boolean write = "createWorkflowDraft".equals(name) || "saveWorkflowDraft".equals(name);
                JsonNode data = stored ? root : root.get("data");
                if (write) {
                    if (data == null || !data.isObject() || versionId == null) return null;
                    JsonNode draft = data.get("draftId");
                    JsonNode base = data.get("baseVersion");
                    hash = text(data.get("definitionSha256"));
                    if (draft == null || !draft.isIntegralNumber() || !draft.canConvertToLong()
                            || draft.longValue() <= 0 || !versionId.equals(draft.asText())
                            || base == null || !base.isIntegralNumber() || !base.canConvertToInt()
                            || base.intValue() < 0 || hash == null || !hash.matches("[0-9a-f]{64}")) return null;
                    if (!stored && (data.get("id") == null || !data.get("id").isIntegralNumber()
                            || !versionId.equals(data.get("id").asText()))) return null;
                    draftId = draft.longValue();
                    baseVersion = base.intValue();
                } else if (!stored) {
                    // A version read returns WorkflowVersionDetailVO; a detail read wraps Workflow.
                    JsonNode returnedId = versionId == null
                            ? (data == null ? null : data.path("workflow").get("id"))
                            : (data == null ? null : data.get("id"));
                    if (returnedId == null || !returnedId.isIntegralNumber()
                            || !(versionId == null ? id : versionId).equals(returnedId.asText())) return null;
                }
            }
        } else if (!absent(resource)) {
            return null;
        }
        return new TrustedWorkflowDraftResult(callId, name,
                new Result(status, code, ref, draftId, baseVersion, hash, validationValid), !stored);
    }

    /** For the server-owned column only. Never decode client processData through this method. */
    public static List<TrustedWorkflowDraftResult> readServerColumn(String value) {
        if (value == null) return List.of();
        try {
            JsonNode root = tree(value);
            if (root == null || !root.isArray() || root.size() > MAX_RESULTS) return List.of();
            List<TrustedWorkflowDraftResult> results = new ArrayList<>();
            Set<String> ids = new HashSet<>();
            for (JsonNode entry : root) {
                if (!entry.isObject() || !entry.path("schemaVersion").isIntegralNumber()
                        || !entry.path("schemaVersion").canConvertToInt()
                        || entry.path("schemaVersion").intValue() != 1
                        || !entry.path("result").isObject()) return List.of();
                TrustedWorkflowDraftResult result = project(text(entry.get("callId")),
                        text(entry.get("toolName")), entry.get("result"), true);
                if (result == null || !ids.add(result.callId)) return List.of();
                results.add(result);
            }
            return List.copyOf(results);
        } catch (Exception invalid) {
            return List.of();
        }
    }

    public static String writeServerColumn(List<TrustedWorkflowDraftResult> values) {
        if (values == null || values.isEmpty()) return null;
        if (values.size() > MAX_RESULTS || values.stream().anyMatch(value -> value == null || !value.invocationResult)
                || values.stream().map(TrustedWorkflowDraftResult::getCallId).distinct().count() != values.size()) {
            throw new IllegalArgumentException("Invalid trusted tool result collection");
        }
        try { return JSON.writeValueAsString(values); }
        catch (Exception failure) { throw new IllegalStateException("Cannot encode trusted tool results", failure); }
    }

    private static JsonNode tree(String value) throws java.io.IOException {
        if (value == null) return null;
        try (JsonParser parser = JSON.createParser(value)) {
            JsonNode root = JSON.readTree(parser);
            return parser.nextToken() == null ? root : null;
        }
    }

    private static boolean validCallId(String value) {
        return value != null && !value.isBlank() && value.length() <= 128
                && value.chars().noneMatch(Character::isISOControl);
    }

    private static boolean positiveId(String value) {
        if (value == null || !value.matches("[1-9][0-9]{0,18}")) return false;
        try { return Long.parseLong(value) > 0; }
        catch (NumberFormatException invalid) { return false; }
    }

    private static String text(JsonNode value) { return value != null && value.isTextual() ? value.textValue() : null; }
    private static boolean absent(JsonNode value) { return value == null || value.isNull(); }
}
