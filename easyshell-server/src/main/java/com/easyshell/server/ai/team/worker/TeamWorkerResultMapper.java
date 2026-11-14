package com.easyshell.server.ai.team.worker;

import com.easyshell.server.ai.team.execution.TeamExecutionCommands;
import com.easyshell.server.ai.team.execution.TeamExecutionTypes.ModelPermit;
import com.easyshell.server.ai.team.model.ModelResult;

/**
 * Trusted accounting boundary using the frozen execution Answer/AnswerUnknownUsage contract.
 * SUCCESS maps to a definitive answer with reported or unknown usage. Unknown usage alone never
 * makes the outcome Uncertain: a successful call can complete while retaining its token reservation.
 * Non-success with requestMayHaveBeenSent=true conservatively maps to Uncertain; a trusted adapter's
 * explicit requestMayHaveBeenSent=false maps to NotSentFailure. Never invent reported zeroes.
 * No worker-local usage/outcome types or reservation settlement are introduced here.
 */
public interface TeamWorkerResultMapper {
    TeamExecutionCommands.ModelResult map(ModelPermit permit, ModelResult result);
}
