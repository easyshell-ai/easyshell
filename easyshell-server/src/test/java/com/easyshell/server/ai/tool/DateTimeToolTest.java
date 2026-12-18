package com.easyshell.server.ai.tool;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class DateTimeToolTest {
    private final DateTimeTool tool = new DateTimeTool();

    @Test void comparesInstantsAcrossClockChangesWithoutGuessingAnOffsetForWallTimes() {
        String first = "2027-11-07T01:30:00-04:00";
        String second = "2027-11-07T01:30:00-05:00";
        assertThat(tool.timeDiff(first, second, "seconds")).contains("3600");
        assertThat(tool.timeDiff(first, "1825569000000", "seconds")).contains("3600");
        assertThat(tool.timeDiff(first, "2027-11-07 01:30:00", "seconds")).contains("UTC");
        assertThat(tool.timeDiff("2027-03-14", "2027-03-15", "minutes")).contains("1440");
        assertThat(tool.parseTime(second, null, null)).contains("UTC", "2027-11-07 06:30:00");
    }
}
