package com.easyshell.server.ai.service;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.util.Set;
import java.util.regex.Pattern;

/** Display linkage only. Authorization and suspension use the server's recorded invocation. */
public final class ChatApprovalReceipt {
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private static final Pattern TASK_ID = Pattern.compile("task_[a-f0-9]{16}");
    private static final Set<String> STATUSES = Set.of("WAITING_CONFIRMATION", "DISPATCHED", "REJECTED",
            "EXPIRED", "STALE", "OUTCOME_UNKNOWN", "COLLECTOR_APPROVED");

    private ChatApprovalReceipt() {}

    public static String waiting(String taskId) {
        return JSON.createObjectNode().put("status", "WAITING_CONFIRMATION")
                .put("confirmationTaskId", taskId).put("executed", false).toString();
    }

    static String taskId(String result) {
        if (result == null || result.length() > 4096 || !result.stripLeading().startsWith("{")) return null;
        try {
            var receipt = JSON.readTree(result);
            if (!STATUSES.contains(receipt.path("status").asText(""))) return null;
            var id = receipt.path("confirmationTaskId").textValue();
            return id != null && TASK_ID.matcher(id).matches() ? id : null;
        } catch (IOException invalid) {
            return null;
        }
    }
}
