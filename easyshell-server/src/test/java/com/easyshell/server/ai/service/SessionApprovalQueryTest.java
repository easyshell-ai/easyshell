package com.easyshell.server.ai.service;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.entity.Task;
import com.easyshell.server.support.TemplateH2Database;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.time.LocalDateTime;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SessionApprovalQueryTest {
    private static final LocalDateTime CUTOFF = LocalDateTime.of(2026, 12, 18, 12, 0);
    private static final String ROOT = "{\"sessionId\":\"Root\"}";
    private final JdbcTemplate db = new JdbcTemplate(new DriverManagerDataSource(
            TemplateH2Database.newUrl(";MODE=MySQL;DATABASE_TO_LOWER=TRUE"), "sa", ""));
    private final SessionApprovalQuery query = new SessionApprovalQuery(db);

    @AfterEach void close() { db.execute("SHUTDOWN"); }

    @Test void onlyExactTopLevelStringIdsReachTheCallerEvenAmongHundredsOfUnrelatedRows() {
        db.update("""
                INSERT INTO task(id,name,status,timeout_seconds,approval_status,provenance_json)
                SELECT CONCAT('unrelated-',x),'other',6,60,'pending','{"sessionId":"elsewhere"}'
                FROM SYSTEM_RANGE(1,500) AS numbers(x)
                """);
        insert("case", "pending", CUTOFF, "{\"sessionId\":\"root\"}");
        insert("space", "pending", CUTOFF, "{\"sessionId\":\"Root \"}");
        insert("wrong-key", "pending", CUTOFF, "{\"sessionID\":\"Root\"}");
        insert("team", "pending", CUTOFF, "{\"sessionId\":\"other\",\"source\":{\"id\":\"Root\",\"sessionId\":\"Root\"}}");
        insert("numeric", "pending", CUTOFF, "{\"sessionId\":123}");
        insert("null-id", "pending", CUTOFF, "{\"sessionId\":null}");
        insert("invalid", "pending", CUTOFF, "{\"sessionId\":\"Root\",");
        insert("array", "pending", CUTOFF, "[{\"sessionId\":\"Root\"}]");
        insert("legacy", "pending", CUTOFF, null);
        insert("exact", "pending", CUTOFF, ROOT);
        insert("quoted", "pending", CUTOFF, "{\"sessionId\":\"a'_%\"}");
        db.execute("SET QUERY_STATISTICS TRUE");
        var result = query.candidates(Set.of("Root", "123", "null", "a'_%"), CUTOFF);
        assertThat(result).extracting(Task::getId).containsExactly("quoted", "exact");
        var row = result.get(1);
        assertThat(row.getName()).isEqualTo("review");
        assertThat(row.getSource()).isEqualTo("ai_auto");
        assertThat(row.getRiskLevel()).isEqualTo("MEDIUM");
        assertThat(row.getApprovalStatus()).isEqualTo("pending");
        assertThat(row.getCreatedAt()).isEqualTo(CUTOFF);
        assertThat(row.getCreatedBy()).isEqualTo(7L);
        assertThat(row.getProvenanceJson()).isEqualTo(ROOT);
        assertThat(row.getScriptContent()).isNull();
        assertThat(row.getTargetAgentIds()).isNull();
        var stats = db.queryForMap("""
                SELECT LOWER(sql_statement) AS sql_text,execution_count,cumulative_row_count
                FROM information_schema.query_statistics WHERE LOWER(sql_statement) LIKE '%from task%'
                """);
        assertThat(((Number) stats.get("execution_count")).intValue()).isOne();
        assertThat(((Number) stats.get("cumulative_row_count")).intValue()).isEqualTo(2);
        assertThat((String) stats.get("sql_text")).doesNotContain("script_content", "target_agent_ids", "select *", "a'_%");
    }

    @Test void cutoffIsStrictOnlyForDatedExpiredRowsAndNullDatesSortLast() {
        insert("pending-old", "pending", CUTOFF.minusYears(1), ROOT);
        insert("expired-old", "expired", CUTOFF.minusSeconds(1), ROOT);
        insert("boundary", "expired", CUTOFF, ROOT);
        insert("recent", "expired", CUTOFF.plusNanos(1000), ROOT);
        insert("approved", "approved", CUTOFF.plusHours(1), ROOT);
        insert("rejected", "rejected", CUTOFF.plusHours(1), ROOT);
        insert("pending-null", "pending", null, ROOT);
        insert("expired-null", "expired", null, ROOT);
        var result = query.candidates(Set.of("Root"), CUTOFF);
        assertThat(result).extracting(Task::getId).containsExactly("recent", "pending-old", "pending-null", "expired-null");
        assertThat(result.get(3).getCreatedAt()).isNull();
    }

    @Test void emptyScopeSkipsSqlAndAThousandSessionsKeepAllPendingCandidatesInOneRead() {
        db.update("""
                INSERT INTO task(id,name,status,timeout_seconds,approval_status,provenance_json)
                SELECT CONCAT('candidate-',x),'review',6,60,'pending','{"sessionId":"s-999"}'
                FROM SYSTEM_RANGE(1,125) AS numbers(x)
                """);
        insert("first", "pending", CUTOFF, "{\"sessionId\":\"s-0\"}");
        var scope = IntStream.range(0, 1000).mapToObj(i -> "s-" + i).collect(Collectors.toSet());
        db.execute("SET QUERY_STATISTICS TRUE");
        assertThat(query.candidates(Set.of(), CUTOFF)).isEmpty();
        var result = query.candidates(scope, CUTOFF);
        assertThat(result).hasSize(126).extracting(Task::getId).contains("first", "candidate-125");
        scope.add("one-too-many");
        assertThatThrownBy(() -> query.candidates(scope, CUTOFF)).isInstanceOf(BusinessException.class);
        assertThat(db.queryForObject("""
                SELECT SUM(execution_count) FROM information_schema.query_statistics
                WHERE LOWER(sql_statement) LIKE '%from task%'
                """, Long.class)).isOne();
    }

    private void insert(String id, String status, LocalDateTime created, String provenance) {
        db.update("""
                INSERT INTO task(id,name,status,timeout_seconds,source,risk_level,approval_status,created_at,
                                 created_by,provenance_json,script_content,target_agent_ids)
                VALUES(?,'review',6,60,'ai_auto','MEDIUM',?,?,7,?,'excluded script','excluded targets')
                """, id, status, created, provenance);
    }
}
