package com.easyshell.server.ai.team.service;

import com.easyshell.server.ai.team.entity.*;
import com.easyshell.server.ai.team.execution.TeamExecutionDependencies;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import static com.easyshell.server.ai.team.service.TeamTranscriptAppender.*;

/** State machine calls this bridge only after session-first locking, within its own transaction. */
@Component
@Transactional(propagation = Propagation.MANDATORY)
public class TeamExecutionLifecycleEvents implements TeamExecutionDependencies.LifecycleEvents {
    private final TeamTranscriptAppender transcript;
    public TeamExecutionLifecycleEvents(TeamTranscriptAppender transcript) { this.transcript = transcript; }

    @Override public void append(AiTeamWorkItem work, AiTeamRun run, AiTeamCall call,
                                 TeamExecutionDependencies.LifecycleActor source) {
        if (work == null || (call != null && run == null)) throw new TeamFailure(400, "INVALID_EXECUTION_EVENT");
        var ledger = new LedgerActor(work.getId(), run == null ? null : run.getId(), call == null ? null : call.getId());
        EventActorSource actor;
        if (source instanceof TeamExecutionDependencies.AgentLifecycleActor) actor = ledger;
        else if (source instanceof TeamExecutionDependencies.UserLifecycleActor user) actor = new UserLifecycleActor(ledger, user.userId());
        else if (source instanceof TeamExecutionDependencies.SystemLifecycleActor) actor = new SystemLifecycleActor(ledger);
        else throw new TeamFailure(400, "INVALID_EXECUTION_EVENT");
        transcript.appendEvent(new EventAppend(work.getSessionId(), actor, new WorkItemChanged(work.getId())));
        if (run != null) transcript.appendEvent(new EventAppend(work.getSessionId(), actor, new RunChanged(work.getId(), run.getId())));
        if (call != null) transcript.appendEvent(new EventAppend(work.getSessionId(), actor, new CallChanged(work.getId(), run.getId(), call.getId())));
    }
}
