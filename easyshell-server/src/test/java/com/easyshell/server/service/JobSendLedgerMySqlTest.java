package com.easyshell.server.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/** Each guarded proof class needs its own fresh isolated schema; retain rows after the proof. */
@EnabledIfEnvironmentVariable(named = "EASYSHELL_LITE_DISPATCH_MYSQL_URL", matches = "(?s).+")
class JobSendLedgerMySqlTest {
    @Test void sendClaimUnknownLateResultAndRollbackAgainstMySql() throws Exception {
        var source = new GuardedDispatchMySqlDataSource();
        try (var connection = source.getConnection()) { source.requireGuardOnly(connection); }
        var evidence = new JobSendLedgerTest();
        evidence.proveSendLedgerOnGuardedDataSource(source);
    }
}
