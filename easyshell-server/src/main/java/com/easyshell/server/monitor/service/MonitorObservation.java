package com.easyshell.server.monitor.service;

import java.time.LocalDateTime;
import java.util.Map;
import java.util.Set;

/** A measured sample published synchronously inside its completion transaction. */
public record MonitorObservation(long probeId, long probeVersion, long runId, String kind, String target,
                                 String agentId, Long generation, LocalDateTime observedAt, String alertJson,
                                  Map<String, MonitorProbeExecutor.Metric> metrics, boolean trusted) {
    public static final Set<String> NETWORK_KINDS = Set.of("HTTP", "TCP", "PING", "BANDWIDTH");

    public MonitorObservation {
        metrics = Map.copyOf(metrics);
    }

    public MonitorObservation(long probeId, long probeVersion, long runId, String kind, String target,
                              String agentId, Long generation, LocalDateTime observedAt, String alertJson,
                              Map<String, MonitorProbeExecutor.Metric> metrics) {
        this(probeId, probeVersion, runId, kind, target, agentId, generation, observedAt, alertJson, metrics, true);
    }
}
