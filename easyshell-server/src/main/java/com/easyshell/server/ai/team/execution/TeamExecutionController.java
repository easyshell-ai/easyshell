package com.easyshell.server.ai.team.execution;

import com.easyshell.server.common.result.R;
import com.easyshell.server.ai.team.service.TeamFailure;
import com.easyshell.server.security.LiteUserAccess;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

import static com.easyshell.server.ai.team.execution.TeamExecutionCommands.*;
import static com.easyshell.server.ai.team.execution.TeamExecutionTypes.*;
import static com.easyshell.server.ai.team.entity.TeamTypes.ExecutionPlan;

@RestController
@RequestMapping("/api/v1/ai/team/sessions/{s}/work-items")
public class TeamExecutionController {
    private final TeamExecutionQueries queries;
    private final LiteUserAccess users;
    private final ObjectProvider<TeamExecutionService> execution;
    private final ObjectProvider<TeamConsultationService> consultation;
    public TeamExecutionController(TeamExecutionQueries queries, LiteUserAccess users, ObjectProvider<TeamExecutionService> execution,
                                   ObjectProvider<TeamConsultationService> consultation) {
        this.queries = queries; this.users = users; this.execution = execution; this.consultation = consultation;
    }
    @GetMapping public R<TeamExecutionViews.Page<TeamExecutionViews.Work>> list(@PathVariable String s,
            @RequestParam(required=false) String topicId, @RequestParam(defaultValue="50") int limit,
            @RequestParam(required=false) String cursor, Authentication auth) {
        return R.ok(queries.works(s, topicId, limit, cursor, auth));
    }
    @GetMapping("/{w}") public R<TeamExecutionViews.Work> work(@PathVariable String s, @PathVariable String w, Authentication auth) {
        return R.ok(queries.work(s, w, auth));
    }
    @GetMapping("/{w}/runs/{r}") public R<TeamExecutionViews.Run> run(@PathVariable String s, @PathVariable String w,
            @PathVariable String r, Authentication auth) { return R.ok(queries.run(s, w, r, auth)); }
    @GetMapping("/{w}/runs/{r}/calls/{c}") public R<TeamExecutionViews.Call> call(@PathVariable String s, @PathVariable String w,
            @PathVariable String r, @PathVariable String c, Authentication auth) { return R.ok(queries.call(s, w, r, c, auth)); }
    @PostMapping("/{w}/cancel") public R<TeamExecutionViews.Work> cancel(@PathVariable String s, @PathVariable String w,
            @RequestBody TeamExecutionRequests.Cancel request, Authentication auth, HttpServletRequest http) {
        var actor = users.requireActive(auth);
        String revision = request.getExpectedRevision();
        if (revision == null || !revision.matches("0|[1-9][0-9]{0,18}")) throw new TeamFailure(400, "INVALID_REVISION");
        long expected;
        try { expected = Long.parseLong(revision); } catch (NumberFormatException e) { throw new TeamFailure(400, "INVALID_REVISION"); }
        var target = queries.cancellationTarget(s, w, auth);
        var ref = new WorkRef(s, target.topicId(), w);
        var authority = new UserCancellation(new Initiator(actor.getId().toString(), http.getRemoteAddr()));
        if (target.plan() == ExecutionPlan.ONE_ROUND_TWO_EXPERTS) {
            var service = consultation.getIfAvailable();
            if (service == null) throw new TeamFailure(503, "EXECUTION_SERVICE_UNAVAILABLE");
            service.cancelTree(new TeamConsultationContract.CancelTree(ref, expected, target.generation(), authority));
        } else if (target.plan() == ExecutionPlan.SINGLE_MODEL) {
            var service = execution.getIfAvailable();
            if (service == null) throw new TeamFailure(503, "EXECUTION_SERVICE_UNAVAILABLE");
            service.expireOrCancel(new ExpireOrCancel(ref, expected, StopReason.CANCEL_REQUESTED, authority));
        } else throw new TeamFailure(409, "EXECUTION_PLAN_UNAVAILABLE");
        return R.ok(queries.work(s, w, auth));
    }
}
