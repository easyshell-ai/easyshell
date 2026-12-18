package com.easyshell.server.ai.orchestrator;

import java.util.regex.Pattern;

/** Leading draft markers travel with the user's text through queue, retry and draft recovery. */
public record ChatResourceSelection(String skillId, String skillPath, String mcpId, String knowledgeId,
                                    String recordRef, String blockRef, boolean invalidReference, String query) {
    private static final Pattern REFERENCE = Pattern.compile(
            "\\A@(?:record:((?:ops|ops_plan|security_scan):[1-9][0-9]{0,18})"
                    + "|block:(local:[a-zA-Z0-9_-]{1,64}:[0-9]{1,19}:[0-9a-f]{64}:[1-9][0-9]{0,4}))(?:\\s+|$)");
    private static final Pattern RESOURCE_PREFIX = Pattern.compile("\\A@(?:skill|mcp|knowledge|record|block):");
    private static final Pattern MARKER = Pattern.compile(
            "\\A@(?:(skill):(ext_[a-f0-9]{40})(?:#([A-Za-z0-9._/-]{1,240}))?|"
                    + "(mcp):(ext_[a-f0-9]{40})|knowledge:(kb_[A-Za-z0-9_-]{1,61}))(?:\\s+|$)");

    public ChatResourceSelection(String skillId, String skillPath, String mcpId, String knowledgeId, String query) {
        this(skillId, skillPath, mcpId, knowledgeId, null, null, false, query);
    }

    public static ChatResourceSelection literal(String input) {
        return new ChatResourceSelection(null, null, null, null, input);
    }

    public static ChatResourceSelection parse(String message) {
        String remaining = message == null ? "" : message.stripLeading();
        var reference = REFERENCE.matcher(remaining);
        if (reference.find()) {
            String query = remaining.substring(reference.end());
            return new ChatResourceSelection(null, null, null, null, reference.group(1), reference.group(2),
                    RESOURCE_PREFIX.matcher(query.stripLeading()).find(), query);
        }
        String skill = null, path = null, mcp = null, knowledge = null;
        for (int i = 0; i < 3; i++) {
            var marker = MARKER.matcher(remaining);
            if (!marker.find()) break;
            if (marker.group(1) != null && skill == null) {
                skill = marker.group(2);
                path = marker.group(3);
            } else if (marker.group(4) != null && mcp == null) {
                mcp = marker.group(5);
            } else if (marker.group(6) != null && knowledge == null) {
                knowledge = marker.group(6);
            } else break;
            remaining = remaining.substring(marker.end());
        }
        if (remaining.startsWith("@record:") || remaining.startsWith("@block:")) {
            return new ChatResourceSelection(null, null, null, null, null, null, true, "");
        }
        boolean selected = skill != null || mcp != null || knowledge != null;
        return new ChatResourceSelection(skill, path, mcp, knowledge, selected ? remaining : message == null ? "" : message);
    }

    public boolean selected() {
        return skillId != null || mcpId != null || knowledgeId != null || referenceSelected() || invalidReference;
    }

    public boolean referenceSelected() {
        return recordRef != null || blockRef != null;
    }
}
