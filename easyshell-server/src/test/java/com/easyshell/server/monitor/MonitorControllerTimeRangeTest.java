package com.easyshell.server.monitor;

import com.easyshell.server.monitor.controller.MonitorController;
import com.easyshell.server.monitor.service.MonitorProbeService;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

class MonitorControllerTimeRangeTest {
    @Test
    void seriesAndTrendsPreserveTheRequestedInstantsAcrossOffsets() {
        var service = mock(MonitorProbeService.class);
        var controller = new MonitorController(service, null);
        String utc = "2026-12-14T03:00:00Z";
        String offset = "2026-12-14T12:30:00+09:00";
        var zone = ZoneId.systemDefault();
        var start = OffsetDateTime.parse(utc).atZoneSameInstant(zone).toLocalDateTime();
        var end = OffsetDateTime.parse(offset).atZoneSameInstant(zone).toLocalDateTime();

        controller.series(21L, "value", utc, offset, null);
        controller.trends(21L, "value", "2026-12-14T11:00:00+08:00", "2026-12-14T03:30:00Z", null);
        verify(service).series(21L, "value", start, end);
        verify(service).trends(21L, "value", start, end);

        controller.series(22L, "value", "2026-12-14T10:00:00", "2026-12-14T11:00:00", null);
        verify(service).series(22L, "value", LocalDateTime.parse("2026-12-14T10:00:00"),
                LocalDateTime.parse("2026-12-14T11:00:00"));
    }
}
