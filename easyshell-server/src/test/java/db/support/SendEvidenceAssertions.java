package db.support;

import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.SQLException;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Exercise the same ledger transitions on both database engines. */
public final class SendEvidenceAssertions {
    private static final String CLAIM = """
            INSERT INTO job_send_attempt(job_id,attempt_id,task_id,agent_id,generation,connection_id,auth_kind,
                state,started_at,lease_until%s)
            VALUES(?,?,?,'host',1,'connection','BOUND','SEND_STARTED','2026-01-01 00:00:00','2026-01-01 00:01:00'%s)
            """;
    private static final String FINISH = """
            UPDATE job_send_attempt SET state='RESULT',result_status=2,finished_at='2026-01-01 00:00:30',
                result_payload='Payload',result_output='Output'%s WHERE job_id=?
            """;
    private static final String COVERAGE = "UPDATE job_send_attempt SET result_coverage=? WHERE job_id=?";

    private SendEvidenceAssertions() {}

    public static void seedHistoricalResult(JdbcTemplate db) {
        String id = "coverage-old";
        job(db, id);
        db.update(CLAIM.formatted("", ""), id, id, id);
        assertThat(db.update(FINISH.formatted(""), id)).isOne();
    }

    public static void verify(JdbcTemplate db) {
        assertThat(db.queryForObject("""
                SELECT result_output FROM job_send_attempt WHERE job_id='coverage-old' AND state='RESULT'
                    AND result_coverage IS NULL AND result_payload='Payload'
                """, String.class)).isEqualTo("Output");
        reject(db, COVERAGE, "COMPLETE", "coverage-old");
        reject(db, "UPDATE job_send_attempt SET result_payload=NULL WHERE job_id='coverage-old'");

        String finish = FINISH.formatted(",result_coverage=?");
        for (String coverage : List.of("COMPLETE", "TRUNCATED", "MISSING")) {
            String id = "coverage-" + coverage;
            job(db, id);
            reject(db, CLAIM.formatted(",result_coverage", ",'COMPLETE'"), id, id, id);
            db.update(CLAIM.formatted("", ""), id, id, id);
            reject(db, COVERAGE, coverage, id);
            if (coverage.equals("TRUNCATED")) {
                db.update("UPDATE job_send_attempt SET state='UNKNOWN' WHERE job_id=?", id);
                reject(db, COVERAGE, coverage, id);
            }
            for (String invalid : List.of("", "UNKNOWN", "complete", "COMPLETE ")) {
                reject(db, finish, invalid, id);
            }
            assertThat(db.update(finish, coverage, id)).isOne();
            reject(db, COVERAGE, null, id);
            reject(db, COVERAGE, coverage.equals("MISSING") ? "COMPLETE" : "MISSING", id);
            reject(db, "UPDATE job_send_attempt SET result_payload='payload' WHERE job_id=?", id);
            reject(db, "UPDATE job_send_attempt SET result_output='output' WHERE job_id=?", id);
            reject(db, "DELETE FROM job_send_attempt WHERE job_id=?", id);
            assertThat(db.queryForObject("SELECT result_coverage FROM job_send_attempt WHERE job_id=?", String.class, id))
                    .isEqualTo(coverage);
        }
    }

    private static void job(JdbcTemplate db, String id) {
        db.update("INSERT INTO task(id,name,status,timeout_seconds) VALUES(?,'coverage',0,30)", id);
        db.update("INSERT INTO task_target_snapshot VALUES(?,1,0)", id);
        db.update("INSERT INTO task_target_snapshot_item VALUES(?,'host',1)", id);
        db.update("UPDATE task_target_snapshot SET completed=1 WHERE task_id=?", id);
        db.update("INSERT INTO job(id,task_id,agent_id,status,target_generation) VALUES(?,?,'host',0,1)", id, id);
    }

    private static void reject(JdbcTemplate db, String sql, Object... args) {
        assertThatThrownBy(() -> db.update(sql, args)).cause().isInstanceOfSatisfying(SQLException.class,
                failure -> assertThat(failure.getSQLState()).isEqualTo("45000"));
    }
}
