package com.easyshell.server.ai.team.worker;

import com.easyshell.server.ai.team.execution.TeamExecutionCommands;
import com.easyshell.server.ai.team.execution.TeamExecutionTypes.ModelPermit;
import com.easyshell.server.ai.team.execution.TeamExecutionTypes.Usage;
import com.easyshell.server.ai.team.model.ModelResult;
import java.util.Objects;

/** Pure mapping only; no bean registration, persistence, settlement or provider invocation. */
public final class DefaultTeamWorkerResultMapper implements TeamWorkerResultMapper {
    @Override public TeamExecutionCommands.ModelResult map(ModelPermit permit, ModelResult result) {
        Objects.requireNonNull(permit);
        Objects.requireNonNull(result);
        if (result.status() == ModelResult.Status.SUCCESS) {
            if (!result.usage().known()) return new TeamExecutionCommands.AnswerUnknownUsage(result.text());
            return new TeamExecutionCommands.Answer(result.text(),
                    new Usage(result.usage().promptTokens(), result.usage().completionTokens(), true));
        }
        if (result.requestMayHaveBeenSent()) {
            return new TeamExecutionCommands.Uncertain("MODEL_" + result.status().name());
        }
        // Trust only the adapter's explicit send evidence, never exception classes or inferred usage.
        return new TeamExecutionCommands.NotSentFailure("MODEL_" + result.status().name());
    }
}
