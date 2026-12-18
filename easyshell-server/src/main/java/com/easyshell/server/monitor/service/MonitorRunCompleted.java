package com.easyshell.server.monitor.service;

/** Published inside the completion transaction, including runs without a valid reading. */
public record MonitorRunCompleted(long probeId, long probeVersion, long runId, boolean readingValid) {}
