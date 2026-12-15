package com.easyshell.server.ai.service;

import com.easyshell.server.common.time.StorageTime;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.ZoneId;

import static org.assertj.core.api.Assertions.assertThat;

class ChatTimestampsTest {

    @Test
    void preservesExactInstantAcrossServerAndBrowserTimezones() {
        Instant original = Instant.parse("2026-11-24T17:32:12.598225+09:00");
        String formatted = ChatTimestamps.toOffsetIso(StorageTime.encode(original));

        assertThat(formatted).isEqualTo("2026-11-24T08:32:12.598225Z");
        Instant instant = Instant.parse(formatted);
        assertThat(instant.atZone(ZoneId.of("Asia/Shanghai")).getHour()).isEqualTo(16);
        assertThat(instant.atZone(ZoneId.of("Asia/Shanghai")).getMinute()).isEqualTo(32);
        assertThat(ChatTimestamps.toOffsetIso(null)).isNull();
    }
}
