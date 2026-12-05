package com.easyshell.server.workflow.engine;

import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;

class WorkflowElapsedTimeTest {
    @Test
    void elapsedDurationNeverGoesNegativeWhenWallClockMovesBackwards() {
        LocalDateTime started = LocalDateTime.parse("2026-12-05T16:00:00.500");
        LocalDateTime finished = LocalDateTime.parse("2026-12-05T16:00:00.100");

        assertThat(WorkflowElapsedTime.nonNegativeMillis(started, finished)).isZero();
    }

    @Test
    void elapsedDurationPreservesPositiveIntervalsAndNullStart() {
        LocalDateTime started = LocalDateTime.parse("2026-12-05T16:00:00.100");
        LocalDateTime finished = LocalDateTime.parse("2026-12-05T16:00:00.500");

        assertThat(WorkflowElapsedTime.nonNegativeMillis(started, finished)).isEqualTo(400L);
        assertThat(WorkflowElapsedTime.nonNegativeMillis(null, finished)).isZero();
    }
}
