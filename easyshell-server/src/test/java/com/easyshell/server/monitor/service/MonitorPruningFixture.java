package com.easyshell.server.monitor.service;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Exercise the package-private history writer under the same source lock as admission and completion. */
public final class MonitorPruningFixture {
    private MonitorPruningFixture() {}

    public static MonitorRetentionService retention(JdbcTemplate jdbc, PlatformTransactionManager transactions) {
        return new MonitorRetentionService(jdbc, new MonitorProbeHistory(jdbc), transactions);
    }

    public static void trim(JdbcTemplate jdbc, PlatformTransactionManager transactions, long probeId) {
        new TransactionTemplate(transactions).executeWithoutResult(tx -> {
            jdbc.queryForObject("SELECT id FROM monitor_probe WHERE id=? FOR UPDATE", Long.class, probeId);
            new MonitorProbeHistory(jdbc).trimRaw(probeId);
        });
    }
}
