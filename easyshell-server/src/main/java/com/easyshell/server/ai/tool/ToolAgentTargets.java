package com.easyshell.server.ai.tool;

import com.easyshell.server.repository.AgentRepository;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;

/** Read-only preflight. Dispatch independently authorizes the caller and locks target generations. */
record ToolAgentTargets(List<String> ids, List<String> invalidIds) {
    private static final int BATCH_SIZE = 500;

    static ToolAgentTargets check(List<String> supplied, AgentRepository agents) {
        var originals = new ArrayList<>(supplied);
        var normalized = originals.stream().map(id -> id == null ? "" : id.trim()).toList();
        var distinct = normalized.stream().filter(id -> !id.isBlank()).distinct().toList();
        var missing = new HashSet<String>();
        for (int start = 0; start < distinct.size(); start += BATCH_SIZE) {
            var batch = distinct.subList(start, Math.min(start + BATCH_SIZE, distinct.size()));
            // Compare the stored spelling in Java: a database collation can match a different opaque ID.
            var existing = new HashSet<>(agents.findActiveAgentIds(batch));
            for (String id : batch) if (!existing.contains(id)) missing.add(id);
        }

        var invalid = new ArrayList<String>();
        for (int i = 0; i < normalized.size(); i++) {
            String id = normalized.get(i);
            if (id.isBlank() || missing.contains(id)) invalid.add(String.valueOf(originals.get(i)));
        }
        return new ToolAgentTargets(normalized, List.copyOf(invalid));
    }
}
