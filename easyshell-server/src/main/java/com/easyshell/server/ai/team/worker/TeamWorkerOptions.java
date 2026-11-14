package com.easyshell.server.ai.team.worker;

import java.time.Duration;
import java.util.Objects;

/** No bean/property registration here. Future activation must gate tick registration AND thread creation. */
public record TeamWorkerOptions(boolean enabled, String workerId, Duration leaseDuration, int scanLimit) {
    public TeamWorkerOptions {
        if (Objects.requireNonNull(workerId).isBlank() || leaseDuration == null || leaseDuration.isZero()
                || leaseDuration.isNegative() || leaseDuration.compareTo(Duration.ofMinutes(5)) > 0
                || scanLimit < 1 || scanLimit > 100) throw new IllegalArgumentException();
    }
    public static TeamWorkerOptions disabled(String workerId) {
        return new TeamWorkerOptions(false, workerId, Duration.ofSeconds(30), 16);
    }
}
