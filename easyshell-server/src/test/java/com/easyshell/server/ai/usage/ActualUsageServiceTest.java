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

/** Synthetic H2 ledger projection over the current chat usage table. */
class ActualUsageServiceTest {
    private JdbcTemplate jdbc;
    private ActualUsageService service;
    private final Instant from = Instant.parse("2026-11-01T00:00:00Z");
    private final Instant to = Instant.parse("2026-11-02T00:00:00Z");

    @BeforeEach void setup() {
        jdbc = new JdbcTemplate(new DriverManagerDataSource(
                "jdbc:h2:mem:usage-" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1"));
        new org.springframework.jdbc.datasource.init.ResourceDatabasePopulator(
                new org.springframework.core.io.ClassPathResource("db/migration/V1_2_24__chat_actual_usage.sql"))
                .execute(jdbc.getDataSource());
        jdbc.execute("CREATE TABLE ai_chat_session(id varchar PRIMARY KEY, parent_session_id varchar)");
        service = new ActualUsageService(jdbc, new ObjectMapper());
    }

    private void session(String id, String parent) {
        jdbc.update("INSERT INTO ai_chat_session(id,parent_session_id) VALUES(?,?)", id, parent);
    }

    private void usage(String id, String session, String outcome, Long input, Long output, String time) {
        jdbc.update("INSERT INTO ai_chat_actual_usage(invocation_id,session_id,agent_identity_id,provider,model,"
                        + "started_at,outcome,input_tokens,output_tokens) VALUES(?,?,?,?,?,?,?,?,?)",
                id, session, "a", "openai", "m", LocalDateTime.parse(time), outcome, input, output);
    }

    private void reported(String id, String session, long input, long output, String time) {
        usage(id, session, "REPORTED", input, output, time);
    }

    private void unknown(String id, String session, String time) {
        usage(id, session, "UNKNOWN", null, null, time);
    }

    private ActualUsageQuery query(ActualUsageQuery.GroupBy group, String model, String agent, String session,
                                   int page, int size) {
        return new ActualUsageQuery(from, to, group, model, agent, session, page, size);
    }

    private ActualUsageQuery scoped(String session, boolean descendants, int page, int size) {
        return new ActualUsageQuery(from, to, ActualUsageQuery.GroupBy.SESSION, null, null, session,
                page, size, descendants);
    }

    @Test void reportedCountsAreRealAndUnknownCannotBecomeCompleteZero() throws Exception {
        reported("reported", "s", 7, 5, "2026-11-01T01:00:00");
        unknown("unknown", "s", "2026-11-01T02:00:00");
        unknown("uncertain", "s", "2026-11-01T03:00:00");
        usage("notSent", "s", "NOT_SENT", null, null, "2026-11-01T04:00:00");
        usage("pending", "s", "RUNNING", null, null, "2026-11-01T05:00:00");
        var report = service.read(query(ActualUsageQuery.GroupBy.MODEL, null, null, null, 0, 20));
        var totals = report.totals();
        assertEquals(5, totals.recordedCalls());
        assertEquals(1, totals.calls());
        assertEquals(2, totals.unknownCalls());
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
        reported("start", "s", 0, 0, "2026-11-01T00:00:00");
        reported("end", "s", 7, 5, "2026-11-02T00:00:00");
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

    @Test void unknownNotSentAndRunningNeverBecomeZeroTokens() {
        unknown("unknown", "s", "2026-11-01T01:00:00");
        usage("notSent", "s", "NOT_SENT", null, null, "2026-11-01T02:00:00");
        usage("running", "s", "RUNNING", null, null, "2026-11-01T03:00:00");
        var totals = service.read(query(ActualUsageQuery.GroupBy.AGENT, null, null, null, 0, 20)).totals();
        assertEquals(3, totals.recordedCalls());
        assertEquals(0, totals.calls());
        assertEquals(1, totals.unknownCalls());
        assertEquals(1, totals.unknownUsageCalls());
        assertEquals(1, totals.pendingCalls());
        assertEquals(1, totals.notSentCalls());
        assertEquals(0, totals.knownInputTokens());
        assertNull(totals.inputTokens());
        assertFalse(totals.complete());
    }

    @Test void rangeAndPaginationAreBounded() {
        assertThrows(BusinessException.class, () -> new ActualUsageQuery(from, from, ActualUsageQuery.GroupBy.DAY, null, null, null, 0, 20));
        assertThrows(BusinessException.class, () -> new ActualUsageQuery(to, from, ActualUsageQuery.GroupBy.DAY, null, null, null, 0, 20));
        assertThrows(BusinessException.class, () -> new ActualUsageQuery(from, from.plusSeconds(32 * 86400), ActualUsageQuery.GroupBy.DAY, null, null, null, 0, 20));
        assertThrows(BusinessException.class, () -> query(ActualUsageQuery.GroupBy.DAY, null, null, null, -1, 20));
        assertThrows(BusinessException.class, () -> query(ActualUsageQuery.GroupBy.DAY, null, null, null, 0, 101));
        jdbc.update("INSERT INTO ai_chat_actual_usage(invocation_id,session_id,agent_identity_id,provider,model,"
                + "started_at,outcome,input_tokens,output_tokens) SELECT 'bulk-'||X,'s','a','openai','m',"
                + "TIMESTAMP '2026-11-01 00:00:00','UNKNOWN',NULL,NULL FROM SYSTEM_RANGE(1,10001)");
        assertThrows(BusinessException.class, () -> service.read(query(ActualUsageQuery.GroupBy.DAY, null, null, null, 0, 20)));
    }

    @Test void recorderContractRejectsInventedUnknownCounts() {
        assertThrows(IllegalArgumentException.class, () -> new ActualUsageRecorder.Observation("id", "s", "a", "p", "m", from,
                ActualUsageRecorder.Outcome.UNKNOWN, 0L, 0L));
        assertThrows(IllegalArgumentException.class, () -> new ActualUsageRecorder.Observation("id", "s", "a", "p", "m", from,
                ActualUsageRecorder.Outcome.REPORTED, null, 0L));
    }

    @Test void descendantsAggregateByInvocationWithoutDoubleCounting() {
        session("root", null);
        session("child", "root");
        session("grandchild", "child");
        session("unrelated", null);
        reported("r1", "root", 10, 2, "2026-11-01T01:00:00");
        reported("c1", "child", 5, 1, "2026-11-01T02:00:00");
        reported("g1", "grandchild", 3, 1, "2026-11-01T03:00:00");
        reported("u1", "unrelated", 100, 100, "2026-11-01T04:00:00");

        var ownOnly = service.read(scoped("root", false, 0, 20));
        assertEquals(1, ownOnly.totals().calls());
        assertEquals(Long.valueOf(10), ownOnly.totals().inputTokens());
        assertEquals(1, ownOnly.own().calls());
        assertEquals(0, ownOnly.descendants().calls());
        assertEquals(0, ownOnly.descendantSessionCount());
        assertFalse(ownOnly.includeDescendants());

        var tree = service.read(scoped("root", true, 0, 20));
        var filtered = service.read(scoped("root", true, 1, 1), java.util.Map.of("grid.key", "child", "grid.sort", "-inputTokens"));
        assertEquals(2, filtered.totalGroups());
        assertEquals("grandchild", filtered.items().get(0).key());
        assertEquals(tree.totals(), filtered.totals());
        assertEquals(3, tree.totals().calls());
        assertEquals(Long.valueOf(18), tree.totals().inputTokens());
        assertEquals(Long.valueOf(4), tree.totals().outputTokens());
        assertEquals(1, tree.own().calls());
        assertEquals(Long.valueOf(10), tree.own().inputTokens());
        assertEquals(2, tree.descendants().calls());
        assertEquals(Long.valueOf(8), tree.descendants().inputTokens());
        assertEquals(2, tree.descendantSessionCount());
        assertTrue(tree.includeDescendants());
        assertEquals(3, tree.totalGroups());
        assertFalse(tree.items().stream().anyMatch(item -> item.key().equals("unrelated")));

        var global = service.read(query(ActualUsageQuery.GroupBy.SESSION, null, null, null, 0, 20));
        assertNull(global.own());
        assertNull(global.descendants());
        assertEquals(0, global.descendantSessionCount());
        assertFalse(global.includeDescendants());
        assertEquals(4, global.totals().calls());
    }

    @Test void descendantCyclesTerminateAndRepeatedObservationsStaySingle() {
        session("a", "b");
        session("b", "a");
        reported("a1", "a", 1, 1, "2026-11-01T01:00:00");
        reported("b1", "b", 2, 2, "2026-11-01T02:00:00");
        var report = service.read(scoped("a", true, 0, 20));
        assertEquals(2, report.totals().calls());
        assertEquals(1, report.descendantSessionCount());

        var recorder = new JdbcActualUsageRecorder(jdbc);
        var observed = new ActualUsageRecorder.Observation("chat:one", "a", "a", "openai", "m", from,
                ActualUsageRecorder.Outcome.REPORTED, 4L, 1L);
        recorder.record(observed);
        recorder.record(observed);
        var deduped = service.read(scoped("a", true, 0, 20));
        assertEquals(3, deduped.totals().calls());
        assertEquals(Long.valueOf(7), deduped.totals().inputTokens());
    }
}
