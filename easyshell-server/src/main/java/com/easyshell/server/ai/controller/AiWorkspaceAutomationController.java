package com.easyshell.server.ai.controller;

import com.easyshell.server.ai.service.ChatReviewService;
import com.easyshell.server.ai.service.MultiRunService;
import com.easyshell.server.ai.service.SessionGoalService;
import com.easyshell.server.common.result.R;
import com.easyshell.server.security.LiteUserAccess;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/api/v1/ai/workspace")
@PreAuthorize("hasRole('USER')")
public class AiWorkspaceAutomationController {
    private final SessionGoalService goals;
    private final ChatReviewService reviews;
    private final MultiRunService multiRun;
    private final LiteUserAccess users;

    public AiWorkspaceAutomationController(SessionGoalService goals, ChatReviewService reviews,
            MultiRunService multiRun, LiteUserAccess users) {
        this.goals = goals;
        this.reviews = reviews;
        this.multiRun = multiRun;
        this.users = users;
    }

    @GetMapping("/sessions/{sessionId}/goal")
    public R<SessionGoalService.GoalView> goal(@PathVariable String sessionId, Authentication auth) {
        return R.ok(goals.get(sessionId, users.requireActive(auth).getId()));
    }

    @PostMapping("/sessions/{sessionId}/goal")
    public R<SessionGoalService.GoalView> createGoal(@PathVariable String sessionId,
            @RequestBody SessionGoalService.CreateRequest request, Authentication auth) {
        return R.ok(goals.create(sessionId, request, users.requireActive(auth).getId()));
    }

    @PostMapping("/sessions/{sessionId}/goal/action")
    public R<SessionGoalService.GoalView> goalAction(@PathVariable String sessionId,
            @RequestBody SessionGoalService.ActionRequest request, Authentication auth) {
        return R.ok(goals.action(sessionId, request, users.requireActive(auth).getId()));
    }

    @GetMapping("/sessions/{sessionId}/review")
    public R<ChatReviewService.ReviewView> review(@PathVariable String sessionId, Authentication auth) {
        return R.ok(reviews.review(sessionId, users.requireActive(auth).getId()));
    }

    @PostMapping("/sessions/{sessionId}/review")
    public R<ChatReviewService.ReviewView> decide(@PathVariable String sessionId,
            @RequestBody ChatReviewService.Decision decision, Authentication auth) {
        return R.ok(reviews.decide(sessionId, decision, users.requireActive(auth).getId()));
    }

    @GetMapping("/multirun")
    public R<List<MultiRunService.GroupView>> multiRuns(Authentication auth) {
        return R.ok(multiRun.list(users.requireActive(auth).getId()));
    }

    @PostMapping("/multirun")
    public R<MultiRunService.GroupView> startMultiRun(@RequestBody MultiRunService.StartRequest request,
            Authentication auth, HttpServletRequest http) {
        return R.ok(multiRun.start(request, users.requireActive(auth).getId(), http.getRemoteAddr()));
    }

    @GetMapping("/multirun/{id}")
    public R<MultiRunService.GroupView> multiRun(@PathVariable String id, Authentication auth) {
        return R.ok(multiRun.get(id, users.requireActive(auth).getId()));
    }

    @PostMapping("/multirun/{id}/stop")
    public R<MultiRunService.GroupView> stopMultiRun(@PathVariable String id, Authentication auth) {
        return R.ok(multiRun.stop(id, users.requireActive(auth).getId()));
    }

    @PostMapping("/multirun/{id}/fusion")
    public R<MultiRunService.GroupView> fuse(@PathVariable String id, Authentication auth, HttpServletRequest http) {
        return R.ok(multiRun.fuse(id, users.requireActive(auth).getId(), http.getRemoteAddr()));
    }
}
