package com.easyshell.server.ai.service;

import com.easyshell.server.ai.service.ChatWorkStateService.WorkView;
import com.easyshell.server.common.time.StorageTime;
import com.easyshell.server.support.TemplateH2Database;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

class ChatWorkProjectionTest {
    private JdbcTemplate jdbc;
    private ChatWorkStateService work;

    @BeforeEach void database() {
        var source = new DriverManagerDataSource(TemplateH2Database.newUrl(), "sa", "");
        jdbc = new JdbcTemplate(source);
        work = new ChatWorkStateService(jdbc, new DataSourceTransactionManager(source));
    }

    @Test void flatProjectionBatchesCountsAndTransfersOnlyGroupedRowsEvenWithLongHistory() {
        int previous = 0;
        for (int size : new int[]{0, 1, 42, 100, 1000, 1001}) {
            if (size > 0) seed(previous + 1, size);
            var rows = measured(size, 1 + (size + 999) / 1000);
            assertThat(rows).hasSize(size);
            for (var row : rows) {
                assertThat(row.unreadCount()).isOne();
                assertThat(row.failedRunCount()).isOne();
                assertThat(row.aggregateUnreadCount()).isOne();
                assertThat(row.aggregateFailedRunCount()).isOne();
                assertThat(row.activeDescendantCount()).isZero();
            }
            previous = size;
        }
        jdbc.update("""
                INSERT INTO ai_chat_message(session_id,role,content)
                SELECT 's1','assistant','many' FROM SYSTEM_RANGE(1,10000)
                """);
        assertThat(byId(measured(1001, 3)).get("s1").unreadCount()).isEqualTo(10001);
    }

    @Test void fullChainMixedChainAndStatelessStarStayWithinThreeDataReads() {
        seed(1, 1000);
        jdbc.update("""
                UPDATE ai_chat_session SET parent_session_id=CONCAT('s',CAST(SUBSTRING(id,2) AS INT)-1)
                WHERE id<>'s1'
                """);
        var chain = byId(measured(1000, 2));
        assertThat(chain).hasSize(1000);
        for (int i = 1; i <= 1000; i++) {
            var row = chain.get("s" + i);
            assertThat(row.aggregateUnreadCount()).isEqualTo(1001 - i);
            assertThat(row.aggregateFailedRunCount()).isEqualTo(1001 - i);
            assertThat(row.activeDescendantCount()).isEqualTo(1000 - i);
        }

        jdbc.update("DELETE FROM ai_chat_work_state WHERE MOD(CAST(SUBSTRING(session_id,2) AS INT),2)=0");
        var mixed = byId(measured(1000, 3));
        assertThat(mixed).hasSize(500);
        for (int i = 1; i < 1000; i += 2) {
            assertThat(mixed.get("s" + i)).isEqualTo(chain.get("s" + i));
        }

        jdbc.update("UPDATE ai_chat_session SET parent_session_id='s1' WHERE id<>'s1'");
        jdbc.update("DELETE FROM ai_chat_work_state WHERE session_id<>'s1'");
        assertThat(measured(1000, 3)).containsExactly(chain.get("s1"));
    }

    @Test void caseInsensitiveWorkIdsKeepOwnAndInheritedCountsUnderTheSessionIds() {
        jdbc.execute("ALTER TABLE ai_chat_work_state ALTER COLUMN session_id VARCHAR_IGNORECASE(64) NOT NULL");
        jdbc.update("""
                INSERT INTO ai_chat_session(id,user_id,title,message_count,parent_session_id) VALUES
                ('root',1,'root',0,NULL),('child',1,'child',0,'root'),('leaf',1,'leaf',0,'child')
                """);
        jdbc.update("""
                INSERT INTO ai_chat_work_state(user_id,session_id,state,viewed_at,last_viewed_message_id) VALUES
                (1,'ROOT','IN_WORK','2026-01-01',10),(1,'CHILD','IN_WORK','2026-01-03',13)
                """);
        jdbc.update("""
                INSERT INTO ai_chat_message(id,session_id,role,content) VALUES
                (11,'root','assistant','x'),(12,'leaf','user','x'),(13,'leaf','assistant','x'),
                (14,'child','assistant','x'),(15,'leaf','assistant','x')
                """);
        run("root", "FAILED", true, "2026-01-02");
        run("child", "FAILED", true, "2026-01-04");
        run("leaf", "INTERRUPTED", true, "2026-01-02");
        run("leaf", "RUNNING", false, "2026-01-02");

        assertThat(measured(3, 3)).extracting(WorkView::sessionId, WorkView::unreadCount, WorkView::failedRunCount,
                        WorkView::aggregateUnreadCount, WorkView::aggregateFailedRunCount, WorkView::activeDescendantCount)
                .containsExactlyInAnyOrder(tuple("root", 1, 1, 5, 3, 1), tuple("child", 1, 1, 2, 1, 1));
    }

    @Test void independentRootWatermarksSurviveCyclesMissingStateAndSharedHistory() {
        jdbc.update("""
                INSERT INTO ai_chat_session(id,user_id,title,message_count,parent_session_id) VALUES
                ('a',1,'a',0,'b'),('b',1,'b',0,'a'),('c',1,'c',0,'b'),('d',1,'d',0,'c'),
                ('foreign',2,'foreign',0,'a'),('gone',1,'gone',0,NULL),('survivor',1,'survivor',0,'gone')
                """);
        // Both roots see c at their own watermarks and d at d's null message watermark.
        jdbc.update("""
                INSERT INTO ai_chat_work_state(user_id,session_id,state,viewed_at,last_viewed_message_id,updated_at) VALUES
                (1,'a','IN_WORK','2025-11-02 01:30:00.123456',11,'2026-01-05'),
                (1,'b','DONE','2025-11-02 01:30:00.123458',14,'2026-01-04'),
                (1,'d','IDLE','2025-11-03',NULL,'2026-01-03'),
                (1,'foreign','DONE','2025-11-03',NULL,'2026-01-02'),
                (1,'gone','IN_WORK','2025-11-01',NULL,'2026-01-01'),
                (1,'survivor','IDLE','2025-11-01',NULL,'2025-12-31'),
                (2,'c','DONE','2025-11-05',100,'2026-01-01')
                """);
        jdbc.update("UPDATE ai_chat_work_state SET started_at='2025-03-09 02:30:00.123456' WHERE session_id='a'");
        jdbc.update("""
                INSERT INTO ai_chat_message(id,session_id,role,content) VALUES
                (10,'a','assistant','x'),(11,'c','assistant','x'),(12,'c','assistant','x'),
                (13,'c','user','x'),(14,'c','tool','x'),(15,'c','assistant','x'),(16,'c','system','x'),
                (17,'d','user','x'),(18,'a','assistant','x'),(19,'foreign','assistant','x')
                """);
        run("a","RUNNING",false,"2025-11-01");
        run("c","FAILED",true,"2025-11-02 01:30:00.123456");
        run("c","INTERRUPTED",true,"2025-11-02 01:30:00.123457");
        run("c","FAILED",true,"2025-11-02 01:30:00.123459");
        run("c","FAILED",false,"2025-11-02 01:30:00.123460");
        run("c","WAITING_INPUT",false,"2025-11-02 01:30:00.123461");
        run("c","COMPLETED",true,"2025-11-02 01:30:00.123462");
        run("d","FAILED",true,"2025-11-02 01:30:00.123463");
        run("foreign","RUNNING",false,"2025-11-02");
        jdbc.update("UPDATE ai_chat_session SET archived_at=CURRENT_TIMESTAMP WHERE id IN ('b','c','foreign')");
        jdbc.update("DELETE FROM ai_chat_session WHERE id='gone'");
        var views = measured(6, 3);
        assertThat(views).extracting(WorkView::sessionId).containsExactly("a","b","d","foreign","survivor");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_chat_work_state WHERE session_id='gone'",
                Integer.class)).isOne();
        var a = views.get(0);
        var b = views.get(1);
        var started = StorageTime.instant(LocalDateTime.parse("2025-03-09T02:30:00.123456"));
        assertThat(a.startedAt()).isEqualTo(started.toString());
        assertThat(a.startedAtEpochMs()).isEqualTo(started.toEpochMilli());
        assertThat(a.viewedAt()).isEqualTo(StorageTime.iso(LocalDateTime.parse("2025-11-02T01:30:00.123456")));
        assertThat(a.unreadCount()).isOne();
        assertThat(a.aggregateUnreadCount()).isEqualTo(5);
        assertThat(b.aggregateUnreadCount()).isEqualTo(3);
        assertThat(a.aggregateFailedRunCount()).isEqualTo(2);
        assertThat(b.aggregateFailedRunCount()).isOne();
        assertThat(a.activeDescendantCount()).isEqualTo(2);
        assertThat(b.activeDescendantCount()).isEqualTo(3);
        assertThat(views.get(3).unreadCount()).isOne();
        assertThat(work.list(2L)).extracting(WorkView::sessionId).containsExactly("c");
    }

    @Test void oversizedTreeKeepsExactlyOneThousandDescendantsInBreadthFirstOrder() {
        seed(1, 1002);
        jdbc.update("UPDATE ai_chat_session SET parent_session_id='s1' WHERE id<>'s1'");
        jdbc.update("UPDATE ai_chat_session SET parent_session_id='s2' WHERE id='s3'");
        jdbc.update("DELETE FROM ai_chat_work_state WHERE session_id NOT IN ('s1','s2')");
        jdbc.update("INSERT INTO ai_chat_message(session_id,role,content) VALUES('s3','user','extra')");
        var result = byId(measured(1002, 3));
        assertThat(result.get("s1").aggregateUnreadCount()).isEqualTo(1001);
        assertThat(result.get("s1").activeDescendantCount()).isEqualTo(1000);
        assertThat(result.get("s2").aggregateUnreadCount()).isEqualTo(3);
    }

    @Test void oversizedCycleClipsIndividualMissingSessionsRatherThanTheirSharedSubtree() {
        seed(1, 1002);
        jdbc.update("""
                UPDATE ai_chat_session SET parent_session_id=CASE WHEN id='s1' THEN 's1002'
                    ELSE CONCAT('s',CAST(SUBSTRING(id,2) AS INT)-1) END
                """);
        jdbc.update("DELETE FROM ai_chat_work_state WHERE session_id NOT IN ('s1','s2')");
        jdbc.update("INSERT INTO ai_chat_message(session_id,role,content) VALUES('s1002','user','extra')");
        run("s1002", "FAILED", true, "2026-01-03");
        run("s1002", "RUNNING", false, "2026-01-03");
        var clipped = byId(measured(1002, 3));
        // s1 omits s1002, whereas s2 omits s1 and includes the extra activity.
        assertThat(clipped.get("s1").aggregateUnreadCount()).isEqualTo(1001);
        assertThat(clipped.get("s1").aggregateFailedRunCount()).isEqualTo(1001);
        assertThat(clipped.get("s1").activeDescendantCount()).isEqualTo(1000);
        assertThat(clipped.get("s2").aggregateUnreadCount()).isEqualTo(1002);
        assertThat(clipped.get("s2").aggregateFailedRunCount()).isEqualTo(1002);
        assertThat(clipped.get("s2").activeDescendantCount()).isEqualTo(1001);
    }

    @Test void workspaceUsesOneActiveBeforeLatestRunPerExistingSessionIncludingArchivedOnes() {
        seed(1, 2);
        jdbc.update("UPDATE ai_chat_session SET archived_at=CURRENT_TIMESTAMP WHERE id='s1'");
        jdbc.update("DELETE FROM ai_chat_session WHERE id='s2'");
        run("s1", "STOPPING", false, "2026-01-02");
        run("s1", "COMPLETED", true, "2026-01-03");
        var facts = jdbc.query(WorkspaceStatusService.RUN_FACTS, WorkspaceStatusService.RUN_MAPPER);
        assertThat(facts).singleElement().satisfies(fact -> {
            assertThat(fact.sessionId()).isEqualTo("s1");
            assertThat(fact.status()).isEqualTo("STOPPING");
            assertThat(fact.finalized()).isFalse();
        });
    }

    private void seed(int first, int last) {
        jdbc.update("""
                INSERT INTO ai_chat_session(id,user_id,title,message_count)
                SELECT CONCAT('s',x),1,'title',1 FROM SYSTEM_RANGE(?,?)
                """, first, last);
        jdbc.update("""
                INSERT INTO ai_chat_work_state(user_id,session_id,state,viewed_at)
                SELECT 1,CONCAT('s',x),'IN_WORK','2026-01-01' FROM SYSTEM_RANGE(?,?)
                """, first, last);
        jdbc.update("""
                INSERT INTO ai_chat_message(session_id,role,content)
                SELECT CONCAT('s',x),'assistant','test' FROM SYSTEM_RANGE(?,?)
                """, first, last);
        jdbc.update("""
                INSERT INTO ai_chat_run_snapshot(run_id,session_id,status,oldest_sequence,latest_sequence,
                    content,content_truncated,events_json,finished,created_at)
                SELECT CONCAT('r',x,'-',finished),CONCAT('s',x),'FAILED',1,0,'',FALSE,'[]',finished,'2026-01-02'
                FROM SYSTEM_RANGE(?,?) CROSS JOIN (VALUES (TRUE),(FALSE)) AS f(finished)
                """, first, last);
    }

    private void run(String session, String status, boolean finished, String created) {
        jdbc.update("""
                INSERT INTO ai_chat_run_snapshot(run_id,session_id,status,oldest_sequence,latest_sequence,
                    content,content_truncated,events_json,finished,created_at)
                VALUES(RANDOM_UUID(),?,?,1,0,'',FALSE,'[]',?,?)
                """, session, status, finished, created);
    }

    private List<WorkView> measured(int sessions, int budget) {
        jdbc.execute("SET QUERY_STATISTICS TRUE");
        try {
            var result = work.list(1L);
            // Count executed SQL (including repeated statements), not JDBC method invocations.
            var reads = jdbc.queryForMap("""
                    SELECT SUM(execution_count) AS reads, SUM(cumulative_row_count) AS fetched
                    FROM information_schema.query_statistics
                    WHERE (LOWER(TRIM(sql_statement)) LIKE 'select%' OR LOWER(TRIM(sql_statement)) LIKE 'with%')
                      AND LOWER(sql_statement) NOT LIKE '%query_statistics%'
                    """);
            assertThat(((Number) reads.get("reads")).intValue()).isBetween(1, budget);
            assertThat(((Number) reads.get("fetched")).longValue()).isLessThanOrEqualTo(5L * sessions);
            return result;
        } finally {
            jdbc.execute("SET QUERY_STATISTICS FALSE");
        }
    }

    private static Map<String, WorkView> byId(List<WorkView> views) {
        return views.stream().collect(Collectors.toMap(WorkView::sessionId, Function.identity()));
    }
}
