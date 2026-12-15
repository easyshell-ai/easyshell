package com.easyshell.server.ai.service;

import com.easyshell.server.ai.security.AiSessionAccess;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class ChatRunStatsServiceTest {
    private JdbcTemplate jdbc;
    private ChatRunStatsService stats;

    @BeforeEach void setup() {
        var source = new DriverManagerDataSource("jdbc:h2:mem:stats-" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        jdbc = new JdbcTemplate(source);
        jdbc.execute("CREATE TABLE ai_chat_actual_usage(session_id varchar,started_at timestamp,outcome varchar,input_tokens bigint,output_tokens bigint)");
        db.support.ChatRunStatsSchema.DDL.forEach(jdbc::execute);
        stats = new ChatRunStatsService(jdbc, mock(AiSessionAccess.class));
    }

    @Test void aggregatesReportedTokensInsideTheRunWindowAndKeepsUnknownsOut() {
        long start = System.currentTimeMillis() - 10_000;
        long end = System.currentTimeMillis();
        LocalDateTime inside = LocalDateTime.ofInstant(java.time.Instant.ofEpochMilli(start + 1000), ZoneOffset.UTC);
        jdbc.update("INSERT INTO ai_chat_actual_usage VALUES('s1',?,'REPORTED',100,20)", inside);
        jdbc.update("INSERT INTO ai_chat_actual_usage VALUES('s1',?,'REPORTED',50,10)", inside.plusSeconds(1));
        jdbc.update("INSERT INTO ai_chat_actual_usage VALUES('s1',?,'UNKNOWN',NULL,NULL)", inside.plusSeconds(2));
        stats.record("r1", "s1", "COMPLETED", start, end, 250L, 4000L, 2000L, 3);
        var view = stats.latest("s1", 1L);
        assertThat(view).isNotNull();
        assertThat(java.time.Instant.parse(view.startedAt()).toEpochMilli()).isEqualTo(start);
        assertThat(java.time.Instant.parse(view.finishedAt()).toEpochMilli()).isEqualTo(end);
        assertThat(view.elapsedMs()).isEqualTo(end - start);
        assertThat(view.inputTokens()).isEqualTo(150L);
        assertThat(view.outputTokens()).isEqualTo(30L);
        assertThat(view.cachedTokens()).isNull();
        assertThat(view.costMicrousd()).isNull();
    }
}
