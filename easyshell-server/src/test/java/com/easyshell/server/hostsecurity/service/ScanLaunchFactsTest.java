package com.easyshell.server.hostsecurity.service;

import com.easyshell.server.ai.service.AiChatRuns;
import com.easyshell.server.hostsecurity.entity.HostSecurityScan;
import com.easyshell.server.hostsecurity.model.HostSecurityLaunchState;
import com.easyshell.server.hostsecurity.model.HostSecurityScanStatus;
import com.easyshell.server.hostsecurity.model.HostSecurityScanType;
import com.easyshell.server.support.TemplateH2Database;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.List;
import java.util.Set;
import java.util.stream.LongStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anySet;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ScanLaunchFactsTest {
    private final JdbcTemplate db = new JdbcTemplate(new DriverManagerDataSource(TemplateH2Database.newUrl(), "sa", ""));

    @AfterEach void close() { db.execute("SHUTDOWN"); }

    @Test void pendingPageDistinguishesClaimsSnapshotsObservationsAndLiveRunsWithoutPerRowSql() {
        db.update("""
                INSERT INTO host_security_scan(id,scan_type,actor_user_id,ai_session_id,active_session_id,
                        submission_key_digest,request_digest,status,request_snapshot_json,version)
                SELECT x,'MANUAL',7,CONCAT('s',x),CONCAT('s',x),CONCAT('key',x),'digest','PENDING','{}',0
                FROM SYSTEM_RANGE(1,200)
                """);
        var scans = LongStream.rangeClosed(1, 200).mapToObj(this::pending).toList();
        db.update("""
                INSERT INTO ai_chat_submission(user_id,key_digest,request_digest,state)
                VALUES(7,?,'digest','UNKNOWN'),(9,?,'digest','UNKNOWN')
                """, digest(1), digest(2));
        db.update("""
                INSERT INTO ai_chat_run_snapshot(run_id,session_id,status,oldest_sequence,latest_sequence,
                    content,content_truncated,events_json,finished) VALUES('r','s3','COMPLETED',1,0,'',FALSE,'[]',TRUE)
                """);
        db.update("""
                INSERT INTO host_security_finding(id,fingerprint,agent_id,generation,severity,type,confidence,title,
                    description,location,verification_json,first_seen_at,last_seen_at,created_by)
                VALUES(4,'fp','host',1,'HIGH','EXPOSURE','LIKELY','title','summary','location','{}',
                       CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,7)
                """);
        db.update("""
                INSERT INTO host_security_observation(scan_id,finding_id,session_id,source,evidence_summary,
                    observed_at,received_at,finding_revision,tool_call_id)
                VALUES(4,4,'s4','AI','summary',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,1,'call')
                """);
        db.update("UPDATE host_security_scan SET version=1 WHERE id=6");
        var runs = mock(AiChatRuns.class);
        when(runs.activeSessionIds(anySet())).thenReturn(Set.of("s5"));
        db.execute("SET QUERY_STATISTICS TRUE");
        var page = ScanLaunchFacts.page(scans, runs, db);
        assertThat(page).hasSize(200);
        assertThat(page.get(2L).canStart()).isTrue();
        assertThat(page.get(200L).canStart()).isTrue();
        for (long id : List.of(1L, 3L, 4L, 5L, 6L)) {
            assertThat(page.get(id).state()).as("scan %s", id).isEqualTo(HostSecurityLaunchState.UNKNOWN);
        }
        assertThat(db.queryForObject("""
                SELECT SUM(execution_count) FROM information_schema.query_statistics
                WHERE UPPER(TRIM(sql_statement)) LIKE 'SELECT %' AND UPPER(sql_statement) NOT LIKE '%QUERY_STATISTICS%'
                """, Long.class)).isEqualTo(2L);
    }

    @Test void onlyExactAssociationsCanIdentifyASubmittedRunAndReservationsAreNotManualStarts() {
        db.update("""
                INSERT INTO host_security_scan(id,scan_type,actor_user_id,ai_session_id,active_session_id,
                        submission_key_digest,request_digest,status,request_snapshot_json,version,ai_run_id)
                VALUES(1,'MANUAL',7,'s1','s1','k1','d','PENDING','{}',0,'r1'),
                      (2,'MANUAL',7,'s2','s2','k2','d','PENDING','{}',0,'r2'),
                      (3,'SCHEDULED',7,'s3','s3','k3','d','PENDING','{}',0,NULL)
                """);
        db.update("""
                INSERT INTO ai_chat_submission(user_id,key_digest,request_digest,state,session_id,run_id)
                VALUES(7,?,'d','ASSOCIATED','s1','r1'),(7,?,'d','ASSOCIATED','s2','OTHER')
                """, digest(1), digest(2));
        var first = pending(1);
        first.setAiRunId("r1");
        var second = pending(2);
        second.setAiRunId("r2");
        var scheduled = pending(3);
        scheduled.setScanType(HostSecurityScanType.SCHEDULED);
        scheduled.setScheduledTaskId(1L);
        scheduled.setOccurrenceId("o");
        scheduled.setActiveScheduleKey("key");
        var page = ScanLaunchFacts.page(List.of(first, second, scheduled), null, db);
        assertThat(page.get(1L).state()).isEqualTo(HostSecurityLaunchState.SUBMITTED);
        assertThat(page.get(2L).state()).isEqualTo(HostSecurityLaunchState.UNKNOWN);
        assertThat(page.get(3L).canStart()).isFalse();
        assertThat(page.get(3L).canArchive()).isTrue();
    }

    @Test void unavailableLedgerDoesNotGrantStartOrObscureTerminalScans() {
        db.execute("ALTER TABLE ai_chat_submission RENAME TO unavailable_ledger");
        var terminal = pending(2);
        terminal.setStatus(HostSecurityScanStatus.COMPLETED);
        var page = ScanLaunchFacts.page(List.of(pending(1), terminal), null, db);
        assertThat(page.get(1L).state()).isEqualTo(HostSecurityLaunchState.UNKNOWN);
        assertThat(page.get(2L).state()).isEqualTo(HostSecurityLaunchState.STARTED);
    }

    private String digest(long id) {
        return HostSecurityJson.sha256(HostSecurityScanService.manualStartKey(id));
    }

    private HostSecurityScan pending(long id) {
        var row = new HostSecurityScan();
        row.setId(id);
        row.setStatus(HostSecurityScanStatus.PENDING);
        row.setActorUserId(7L);
        row.setScanType(HostSecurityScanType.MANUAL);
        row.setAiSessionId("s" + id);
        row.setActiveSessionId(row.getAiSessionId());
        row.setVersion(0L);
        return row;
    }
}
