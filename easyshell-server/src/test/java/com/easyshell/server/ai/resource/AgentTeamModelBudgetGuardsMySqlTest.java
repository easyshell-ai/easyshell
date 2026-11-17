package com.easyshell.server.ai.resource;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/** Requires a fresh guarded proof schema; never runs against a developer database. */
@EnabledIfEnvironmentVariable(named="EASYSHELL_RESOURCE_MYSQL_URL",matches="(?s).+")
class AgentTeamModelBudgetGuardsMySqlTest {
    @Test void mysqlTriggerSyntaxNestedWritesAndRawSqlGuards() throws Exception {
        var source=new GuardedResourceMySqlDataSource();
        try(var c=source.getConnection()) {
            source.requireGuardOnly(c);
            AgentTeamModelBudgetGuardsTest.prove(c);
            try(var second=source.getConnection()) {
                AgentTeamModelBudgetGuardsTest.proveOldSnapshotCannotOversubscribe(c,second);
                AgentTeamModelBudgetGuardsTest.proveStaleChargeCannotRestoreHistoricalReservation(c,second);
                AgentTeamModelBudgetGuardsTest.proveSettledRevisionAndDelegatedSnapshots(c,second);
                AgentTeamModelBudgetGuardsTest.proveStaleSlotCannotUndoOverage(c,second);
                AgentTeamModelBudgetGuardsTest.proveConcurrentOverageBlocksAdmission(c,second);
                AgentTeamModelBudgetGuardsTest.proveAdmissionBeforeOverage(c,second);
                AgentTeamModelBudgetGuardsTest.proveDeadlockRollbackAndAccountingRetry(c,second);
            }
            AgentTeamModelBudgetGuardsTest.proveUnknownRetainsReservation(c);
            AgentTeamModelBudgetGuardsTest.proveReportedOverage(c);
        }
    }
}
