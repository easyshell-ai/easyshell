package com.easyshell.server.ai.orchestrator;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.regex.Pattern;

/** A business fact for one application invocation, independent of callback and run completion. */
public record ToolOutcome(String invocationId, String toolName, Status status, String code) {
    public enum Status { SUCCEEDED, ACCEPTED, REJECTED, FAILED, WAITING, CANCELLED, TIMED_OUT, UNKNOWN }

    private static final Pattern ID = Pattern.compile("[A-Za-z0-9_.:-]{1,128}");
    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9_-]{1,128}");
    private static final Pattern CODE = Pattern.compile("[A-Z][A-Z0-9_]{0,95}");

    public ToolOutcome {
        if (invocationId == null || !ID.matcher(invocationId).matches()
                || toolName == null || !NAME.matcher(toolName).matches()
                || status == null || code == null || !CODE.matcher(code).matches()) {
            throw new IllegalArgumentException("Invalid tool outcome");
        }
    }

    public boolean matches(String id, String name) {
        return invocationId.equals(id) && toolName.equals(name);
    }

    /** Only for the dedicated field of a server event or sealed segment, never a callback payload. */
    public static ToolOutcome restore(JsonNode value, String id, String name) {
        if (value == null || !value.isObject() || value.size() != 4 || !value.path("status").isTextual()) return null;
        try {
            var outcome = new ToolOutcome(value.path("invocationId").textValue(), value.path("toolName").textValue(),
                    Status.valueOf(value.get("status").textValue()), value.path("code").textValue());
            return outcome.matches(id, name) ? outcome : null;
        } catch (IllegalArgumentException invalid) {
            return null;
        }
    }
}
