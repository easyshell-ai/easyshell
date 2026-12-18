package com.easyshell.server.monitor;

import com.easyshell.server.ai.ops.MonitorProbeAccess;
import com.easyshell.server.monitor.controller.MonitorController;
import com.easyshell.server.monitor.service.MonitorProbeService;
import com.easyshell.server.security.ActiveUser;
import org.junit.jupiter.api.Test;

import com.easyshell.server.common.exception.BusinessException;
import java.time.OffsetDateTime;
import java.time.ZoneId;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

class MonitorControllerTimeRangeTest {
    @Test
    void seriesAndTrendsPreserveTheRequestedInstantsAcrossOffsets() {
        var service = mock(MonitorProbeService.class);
        var controller = new MonitorController(service, null, mock(MonitorProbeAccess.class));
        var actor = new ActiveUser(1L, "owner");
        String utc = "2026-12-14T03:00:00Z";
        String offset = "2026-12-14T12:30:00+09:00";
        var zone = ZoneId.systemDefault();
        var start = OffsetDateTime.parse(utc).atZoneSameInstant(zone).toLocalDateTime();
        var end = OffsetDateTime.parse(offset).atZoneSameInstant(zone).toLocalDateTime();

        controller.series(21L, "value", utc, offset, actor);
        controller.trends(21L, "value", "2026-12-14T11:00:00+08:00", "2026-12-14T03:30:00Z", actor);
        verify(service).series(21L, "value", start, end);
        verify(service).trends(21L, "value", start, end);

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> controller.series(22L, "value",
                        "2026-12-14T10:00:00", "2026-12-14T11:00:00", actor))
                .isInstanceOf(BusinessException.class).hasMessage("TIME_OFFSET_REQUIRED");
    }
}
