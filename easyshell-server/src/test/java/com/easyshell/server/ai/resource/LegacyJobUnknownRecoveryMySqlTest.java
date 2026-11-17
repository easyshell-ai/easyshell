package com.easyshell.server.ai.resource;

import com.easyshell.server.service.LegacyJobUnknownRecoveryTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/** Consumes its own fresh guard-only resource schema and retains evidence. No clean or repair. */
@EnabledIfEnvironmentVariable(named = "EASYSHELL_RESOURCE_MYSQL_URL", matches = "(?s).+")
class LegacyJobUnknownRecoveryMySqlTest {
    @Test void historicalUpgradeRecoveryAndAtomicClaimVisibility() throws Exception {
        var source = new GuardedResourceMySqlDataSource();
        try (var c = source.getConnection()) { source.requireGuardOnly(c); }
        var proof = new LegacyJobUnknownRecoveryTest();
        proof.prepare(source); proof.proveRecovery(); proof.proveClaimRace();
    }
}
