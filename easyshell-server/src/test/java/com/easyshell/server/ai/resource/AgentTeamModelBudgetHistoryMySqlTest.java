package com.easyshell.server.ai.resource;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/** Run each method separately with its own newly provisioned guard-only schema. */
@EnabledIfEnvironmentVariable(named="EASYSHELL_RESOURCE_MYSQL_URL",matches="(?s).+")
class AgentTeamModelBudgetHistoryMySqlTest {
    @Test void historicalDebt() throws Exception {
        var source=new GuardedResourceMySqlDataSource();
        try(var c=source.getConnection()) {
            source.requireGuardOnly(c);
            AgentTeamModelBudgetGuardsTest.proveHistoricalOverage(c);
        }
    }
    @Test void settledInsert() throws Exception {
        var source=new GuardedResourceMySqlDataSource();
        try(var c=source.getConnection()) {
            source.requireGuardOnly(c);
            AgentTeamModelBudgetGuardsTest.proveSettledInsert(c);
        }
    }
}
