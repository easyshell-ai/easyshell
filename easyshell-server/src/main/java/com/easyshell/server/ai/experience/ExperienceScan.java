package com.easyshell.server.ai.experience;

import com.easyshell.server.common.exception.BusinessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.ResultSetExtractor;
import org.springframework.jdbc.core.RowCallbackHandler;

import java.util.concurrent.CancellationException;

/** An incomplete source must be reported as unavailable, not an authoritative empty search. */
final class ExperienceScan {
    private static final int MAX_ROWS = 10_000;

    private ExperienceScan() {}

    static void rows(JdbcTemplate jdbc, String sql, Object parameter, RowCallbackHandler consume) {
        long start = System.nanoTime();
        jdbc.query(connection -> {
            var statement = connection.prepareStatement(sql + " LIMIT " + (MAX_ROWS + 1));
            if (parameter != null) statement.setObject(1, parameter);
            statement.setQueryTimeout(3);
            if ("MySQL".equals(connection.getMetaData().getDatabaseProductName())) {
                statement.setFetchSize(Integer.MIN_VALUE);
            }
            return statement;
        }, (ResultSetExtractor<Void>) rows -> {
            int count = 0;
            while (rows.next()) {
                if (Thread.currentThread().isInterrupted()) throw new CancellationException();
                if (++count > MAX_ROWS || System.nanoTime() - start > 3_000_000_000L) {
                    throw new BusinessException(503, "EXPERIENCE_SCAN_LIMIT");
                }
                consume.processRow(rows);
            }
            return null;
        });
    }
}
