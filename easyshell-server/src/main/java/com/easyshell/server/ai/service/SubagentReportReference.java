package com.easyshell.server.ai.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.Locale;

/** Server-owned provenance for a background history row. Never parse the message body for identity. */
record SubagentReportReference(String notificationId, Long queueItemId, String childSessionId, String childRunId,
                               String terminalStatus, String agentName, String description) {
    private static final ObjectMapper JSON = new ObjectMapper();

    static SubagentReportReference from(SubagentTerminalNotificationService.Notification row) {
        return new SubagentReportReference(row.notificationId(), row.queueItemId(), row.childSessionId(),
                row.childRunId(), row.terminalStatus(), row.agentName(), row.description());
    }

    String encode() {
        if (queueItemId == null) throw new IllegalStateException("Report not admitted to inbox");
        try {
            return JSON.writeValueAsString(this);
        } catch (JsonProcessingException invalid) {
            throw new IllegalStateException("Cannot encode report reference", invalid);
        }
    }

    static SubagentReportReference decode(String data) {
        try {
            return JSON.readValue(data, SubagentReportReference.class);
        } catch (JsonProcessingException invalid) {
            throw new IllegalStateException("Invalid report reference", invalid);
        }
    }

    String render(String body) {
        return "<background-result kind=\"subagent\""
                + " notificationId=\"" + attribute(notificationId) + "\""
                + " childSessionId=\"" + attribute(childSessionId) + "\""
                + " childRunId=\"" + attribute(childRunId) + "\""
                + " agent=\"" + attribute(agentName) + "\""
                + " state=\"" + terminalStatus.toLowerCase(Locale.ROOT) + "\""
                + " description=\"" + attribute(description) + "\">\n"
                + body + "\n</background-result>";
    }

    private static String attribute(String value) {
        return value == null ? "" : value.replace("\"", "'").replace("\n", " ").replace("\r", " ").trim();
    }
}
