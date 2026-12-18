package com.easyshell.server.service;

import org.springframework.jdbc.core.JdbcTemplate;

/** Count actual H2 SELECT executions, excluding fixture setup, mutations and the counter itself. */
final class HostBatchReadCount {
    private final JdbcTemplate jdbc;
    private long baseline;

    HostBatchReadCount(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
        jdbc.execute("SET QUERY_STATISTICS TRUE");
        baseline = total();
    }

    long reads() {
        long count = total();
        long delta = count - baseline;
        baseline = count;
        return delta;
    }

    private long total() {
        return jdbc.queryForObject("""
                SELECT COALESCE(SUM(execution_count),0) FROM information_schema.query_statistics
                WHERE (UPPER(TRIM(sql_statement)) LIKE 'SELECT %' OR UPPER(TRIM(sql_statement)) LIKE 'WITH %')
                  AND UPPER(sql_statement) NOT LIKE '%QUERY_STATISTICS%'
                """, Long.class);
    }
}
