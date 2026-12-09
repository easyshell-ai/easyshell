package com.easyshell.server.service.facts;

import java.time.Instant;
import java.util.List;
import java.util.Map;

public record HostFactsView(String agentId, long generation, Run latestRun, List<Section> sections) {

    public record Run(long runId, String taskId, String status, String reason, Instant startedAt, Instant finishedAt) {
    }

    public record Section(String code, String state, Instant observedAt, Instant lastAttemptAt, String reason,
                          Map<String, String> facts) {
    }
}
