package com.easyshell.server.ai.service;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;

import static org.assertj.core.api.Assertions.assertThat;

class ChatTimestampsTest {

    @Test
    void preservesExactInstantAcrossServerAndBrowserTimezones() {
        LocalDateTime tokyoLocal = LocalDateTime.of(2026, 11, 24, 17, 32, 12, 598_225_000);
        String formatted = ChatTimestamps.toOffsetIso(tokyoLocal, ZoneId.of("Asia/Tokyo"));

        assertThat(formatted).isEqualTo("2026-11-24T17:32:12.598225+09:00");
        Instant instant = OffsetDateTime.parse(formatted).toInstant();
        assertThat(instant.atZone(ZoneId.of("Asia/Shanghai")).getHour()).isEqualTo(16);
        assertThat(instant.atZone(ZoneId.of("Asia/Shanghai")).getMinute()).isEqualTo(32);
        assertThat(ChatTimestamps.toOffsetIso(null)).isNull();
    }
}
