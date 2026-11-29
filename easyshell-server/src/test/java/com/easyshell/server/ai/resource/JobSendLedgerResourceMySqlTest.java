package com.easyshell.server.ai.resource;

import com.easyshell.server.service.JobSendLedgerTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/** Reuses the scoped resource proof account and nonce guard. No provisioning or cleanup;
 * this class consumes its own fresh guard-only schema and retains the resulting evidence. */
@EnabledIfEnvironmentVariable(named = "EASYSHELL_RESOURCE_MYSQL_URL", matches = "(?s).+")
class JobSendLedgerResourceMySqlTest {
    @Test void sendClaimsUnknownReconciliationRollbackAndImmutableGuards() throws Exception {
        var source = new GuardedResourceMySqlDataSource();
        try (var connection = source.getConnection()) {
            source.requireGuardOnly(connection);
        }
        new JobSendLedgerTest().proveSendLedgerOnGuardedDataSource(source);
    }
}
