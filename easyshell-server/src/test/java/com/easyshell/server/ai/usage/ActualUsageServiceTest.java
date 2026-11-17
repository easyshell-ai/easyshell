package com.easyshell.server.ai.usage;

import com.easyshell.server.common.exception.BusinessException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/** Synthetic H2 ledger projection: no provider inference or team runtime is exercised here. */
class ActualUsageServiceTest {
    private JdbcTemplate jdbc;
    private ActualUsageService service;
    private final Instant from = Instant.parse("2026-11-01T00:00:00Z");
    private final Instant to = Instant.parse("2026-11-02T00:00:00Z");

    @BeforeEach void setup() {
        jdbc = new JdbcTemplate(new DriverManagerDataSource("jdbc:h2:mem:usage-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1"));
        jdbc.execute("CREATE TABLE ai_team_model_input(id varchar PRIMARY KEY,session_id varchar,config_json varchar)");
        jdbc.execute("CREATE TABLE ai_team_call(id varchar PRIMARY KEY,session_id varchar,speaker_agent_identity_id varchar,"
                + "status varchar,usage_status varchar,usage_json varchar,created_at timestamp,model_input_id varchar,call_kind varchar,"
                + "reserved_tokens bigint,settled_tokens bigint)");
        new org.springframework.jdbc.datasource.init.ResourceDatabasePopulator(
                new org.springframework.core.io.ClassPathResource("db/migration/V1_2_24__chat_actual_usage.sql"))
                .execute(jdbc.getDataSource());
        jdbc.update("INSERT INTO ai_team_model_input VALUES('i','s','{\"provider\":\"openai\",\"model\":\"m\",\"baseUrl\":\"secret\"}')");
        service = new ActualUsageService(jdbc, new ObjectMapper());
    }

    private void row(String id, String status, String usageStatus, String usage, String time, String kind) {
        jdbc.update("INSERT INTO ai_team_call VALUES(?,'s','a',?,?,?,?, 'i',?,999999,888888)",
                id, status, usageStatus, usage, LocalDateTime.parse(time), kind);
    }
    private ActualUsageQuery query(ActualUsageQuery.GroupBy group, String model, String agent, String session, int page, int size) {
        return new ActualUsageQuery(from, to, group, model, agent, session, page, size);
    }

    @Test void reportedCountsAreRealAndUnknownCannotBecomeCompleteZero() throws Exception {
        row("reported", "SUCCEEDED", "REPORTED", "{\"inputTokens\":7,\"outputTokens\":5}", "2026-11-01T01:00:00", "MODEL");
        row("unknown", "SUCCEEDED", "UNKNOWN", "{}", "2026-11-01T02:00:00", "MODEL");
        row("uncertain", "UNKNOWN", "UNKNOWN", "{}", "2026-11-01T03:00:00", "MODEL");
        row("notSent", "FAILED", "NOT_SENT", "{}", "2026-11-01T04:00:00", "MODEL");
        row("pending", "RUNNING", "UNKNOWN", null, "2026-11-01T05:00:00", "MODEL");
        row("tool", "SUCCEEDED", "REPORTED", "{\"inputTokens\":1000,\"outputTokens\":1000}", "2026-11-01T06:00:00", "TOOL");
        var report = service.read(query(ActualUsageQuery.GroupBy.MODEL, null, null, null, 0, 20));
        var totals = report.totals();
        assertEquals(5, totals.recordedCalls());
        assertEquals(2, totals.calls());
        assertEquals(1, totals.unknownCalls());
        assertEquals(2, totals.unknownUsageCalls());
        assertEquals(1, totals.pendingCalls());
        assertEquals(1, totals.notSentCalls());
        assertEquals(7, totals.knownInputTokens());
        assertEquals(5, totals.knownOutputTokens());
        assertNull(totals.inputTokens());
        assertNull(totals.outputTokens());
        assertFalse(totals.complete());
        assertEquals("openai/m", report.items().get(0).key());
        assertFalse(report.legacyChatCovered());
        assertFalse(new ObjectMapper().findAndRegisterModules().writeValueAsString(report).contains("secret"));
    }

    @Test void utcHalfOpenBoundaryFiltersAndPagination() {
        row("start", "SUCCEEDED", "REPORTED", "{\"inputTokens\":0,\"outputTokens\":0}", "2026-11-01T00:00:00", "MODEL");
        row("end", "SUCCEEDED", "REPORTED", "{\"inputTokens\":7,\"outputTokens\":5}", "2026-11-02T00:00:00", "MODEL");
        for (var group : ActualUsageQuery.GroupBy.values()) {
            var report = service.read(query(group, "m", "a", "s", 0, 1));
            assertEquals(1, report.totalGroups());
            assertEquals(1, report.totals().calls());
            assertEquals(Long.valueOf(0), report.totals().inputTokens());
            assertTrue(report.totals().complete());
            assertEquals("UTC", report.timezone());
            assertTrue(service.read(query(group, "m", "a", "s", 1, 1)).items().isEmpty());
        }
        assertEquals(0, service.read(query(ActualUsageQuery.GroupBy.DAY, "other", null, null, 0, 20)).totalGroups());
        assertEquals(0, service.read(query(ActualUsageQuery.GroupBy.DAY, null, "other", null, 0, 20)).totalGroups());
        assertEquals(0, service.read(query(ActualUsageQuery.GroupBy.DAY, null, null, "other", 0, 20)).totalGroups());
    }

    @Test void malformedOrMissingReportedUsageIsUnknown() {
        for (String value : new String[]{null, "bad-json", "{}", "{\"inputTokens\":-1,\"outputTokens\":1}",
                "{\"inputTokens\":1.2,\"outputTokens\":1}", "{\"inputTokens\":999999999999999999999,\"outputTokens\":1}"}) {
            row(UUID.randomUUID().toString(), "FAILED", "REPORTED", value, "2026-11-01T01:00:00", "MODEL");
        }
        var totals = service.read(query(ActualUsageQuery.GroupBy.DAY, null, null, null, 0, 20)).totals();
        assertEquals(6, totals.calls());
        assertEquals(6, totals.unknownUsageCalls());
        assertNull(totals.inputTokens());
        assertEquals(0, totals.knownInputTokens());
    }

    @Test void rangeAndPaginationAreBounded() {
        assertThrows(BusinessException.class, () -> new ActualUsageQuery(from, from, ActualUsageQuery.GroupBy.DAY, null, null, null, 0, 20));
        assertThrows(BusinessException.class, () -> new ActualUsageQuery(to, from, ActualUsageQuery.GroupBy.DAY, null, null, null, 0, 20));
        assertThrows(BusinessException.class, () -> new ActualUsageQuery(from, from.plusSeconds(32 * 86400), ActualUsageQuery.GroupBy.DAY, null, null, null, 0, 20));
        assertThrows(BusinessException.class, () -> query(ActualUsageQuery.GroupBy.DAY, null, null, null, -1, 20));
        assertThrows(BusinessException.class, () -> query(ActualUsageQuery.GroupBy.DAY, null, null, null, 0, 101));
        jdbc.update("INSERT INTO ai_team_call SELECT 'bulk-'||X,'s','a','SUCCEEDED','UNKNOWN','{}',TIMESTAMP '2026-11-01 00:00:00','i','MODEL',0,0 FROM SYSTEM_RANGE(1,10001)");
        assertThrows(BusinessException.class, () -> service.read(query(ActualUsageQuery.GroupBy.DAY, null, null, null, 0, 20)));
    }

    @Test void recorderContractRejectsInventedUnknownCounts() {
        assertThrows(IllegalArgumentException.class, () -> new ActualUsageRecorder.Observation("id", "s", "a", "p", "m", from,
                ActualUsageRecorder.Outcome.UNKNOWN, 0L, 0L));
        assertThrows(IllegalArgumentException.class, () -> new ActualUsageRecorder.Observation("id", "s", "a", "p", "m", from,
                ActualUsageRecorder.Outcome.REPORTED, null, 0L));
    }

    @Test void combinesChatAndTeamWithoutRepeatedInvocationInflation() {
        row("team", "SUCCEEDED", "REPORTED", "{\"inputTokens\":7,\"outputTokens\":5}", "2026-11-01T01:00:00", "MODEL");
        var recorder = new JdbcActualUsageRecorder(jdbc);
        var observed = new ActualUsageRecorder.Observation("chat:one", "s", "a", "openai", "m", from,
                ActualUsageRecorder.Outcome.REPORTED, 11L, 13L);
        recorder.record(observed);
        recorder.record(observed);
        var report = service.read(query(ActualUsageQuery.GroupBy.MODEL, null, null, null, 0, 20));
        assertEquals(2, report.totals().calls());
        assertEquals(Long.valueOf(18), report.totals().inputTokens());
        assertEquals(Long.valueOf(18), report.totals().outputTokens());
        assertEquals(1, report.totalGroups());
        assertEquals("TEAM_AND_RECORDED_CHAT", report.coverage());
        assertEquals(from, report.firstRecordedChatAt());
        assertFalse(report.historicalChatCovered());
        recorder.record(new ActualUsageRecorder.Observation("chat:running", "s", null, "openai", "m", from,
                ActualUsageRecorder.Outcome.RUNNING, null, null));
        var pending = service.read(query(ActualUsageQuery.GroupBy.AGENT, null, null, null, 0, 20));
        assertEquals(1, pending.totals().pendingCalls());
        assertNull(pending.totals().inputTokens());
        assertTrue(pending.items().stream().anyMatch(item -> item.key().equals("UNKNOWN")));
    }
}
