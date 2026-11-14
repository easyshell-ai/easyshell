package com.easyshell.server.ai.team.controller;

import com.easyshell.server.ai.team.dto.TeamRequests;
import com.easyshell.server.ai.team.service.TeamService;
import com.easyshell.server.ai.team.vo.TeamViews;
import com.easyshell.server.common.result.R;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import java.util.List;

/** Storage API only. Service owns active-user checks and all feature/relationship guards. */
@RestController
@RequestMapping("/api/v1/ai/team")
public class TeamController {
    private final TeamService teams;
    public TeamController(TeamService teams) { this.teams = teams; }

    @PostMapping("/sessions")
    public ResponseEntity<R<TeamViews.Reception>> create(@RequestBody TeamRequests.CreateSession body,
            @RequestHeader("Idempotency-Key") String key, Authentication auth, HttpServletRequest request) {
        return ok(teams.create(body, key, auth, request.getRemoteAddr()));
    }

    @GetMapping("/sessions/{sessionId}")
    public ResponseEntity<R<TeamViews.Session>> detail(@PathVariable String sessionId, Authentication auth) {
        return ok(teams.detail(sessionId, auth));
    }

    @GetMapping("/sessions/{sessionId}/participants")
    public ResponseEntity<R<List<TeamViews.Participant>>> participants(@PathVariable String sessionId, Authentication auth) {
        return ok(teams.participants(sessionId, auth));
    }

    @PostMapping("/sessions/{sessionId}/participants")
    public ResponseEntity<R<TeamViews.Reception>> invite(@PathVariable String sessionId,
            @RequestBody TeamRequests.Invite body, @RequestHeader("Idempotency-Key") String key, Authentication auth) {
        return ok(teams.invite(sessionId, key, body, auth));
    }

    @PostMapping("/sessions/{sessionId}/participants/{participantId}/leave")
    public ResponseEntity<R<TeamViews.Reception>> leave(@PathVariable String sessionId, @PathVariable String participantId,
            @RequestBody TeamRequests.Revision body, @RequestHeader("Idempotency-Key") String key, Authentication auth) {
        return ok(teams.leave(sessionId, participantId, key, body, auth));
    }

    @GetMapping("/sessions/{sessionId}/topics")
    public ResponseEntity<R<List<TeamViews.Topic>>> topics(@PathVariable String sessionId, Authentication auth) {
        return ok(teams.topics(sessionId, auth));
    }

    @PostMapping("/sessions/{sessionId}/topics")
    public ResponseEntity<R<TeamViews.Reception>> createTopic(@PathVariable String sessionId,
            @RequestBody TeamRequests.CreateTopic body, @RequestHeader("Idempotency-Key") String key, Authentication auth) {
        return ok(teams.createTopic(sessionId, key, body, auth));
    }

    @PostMapping("/sessions/{sessionId}/messages")
    public ResponseEntity<R<TeamViews.Reception>> send(@PathVariable String sessionId,
            @RequestBody TeamRequests.SendMessage body, @RequestHeader("Idempotency-Key") String key, Authentication auth, HttpServletRequest request) {
        return ok(teams.send(sessionId, key, body, auth, request.getRemoteAddr()));
    }

    @GetMapping("/sessions/{sessionId}/messages")
    public ResponseEntity<R<TeamViews.Page<TeamViews.Message>>> history(@PathVariable String sessionId,
            @RequestParam(required = false) String topicId, @RequestParam(required = false) String cursor,
            @RequestParam(defaultValue = "50") int limit, Authentication auth) {
        return ok(teams.history(sessionId, topicId, cursor, limit, auth));
    }

    @GetMapping("/sessions/{sessionId}/events")
    public ResponseEntity<R<TeamViews.Page<TeamViews.Event>>> events(@PathVariable String sessionId,
            @RequestParam(required = false) String topicId, @RequestParam(required = false) String cursor,
            @RequestParam(defaultValue = "50") int limit, Authentication auth) {
        return ok(teams.events(sessionId, topicId, cursor, limit, auth));
    }

    /** May deterministically reject expired ACCEPTED; never applies a request or starts execution. */
    @GetMapping("/sessions/{sessionId}/reception-operations/{receptionId}")
    public ResponseEntity<R<TeamViews.Reception>> reception(@PathVariable String sessionId,
            @PathVariable String receptionId, Authentication auth) {
        return ok(teams.reception(sessionId, receptionId, auth));
    }

    @PostMapping("/sessions/{sessionId}/reception-operations/by-idempotency-key")
    public ResponseEntity<R<TeamViews.Reception>> receptionByKey(@PathVariable String sessionId,
            @RequestBody TeamRequests.ReceptionLookup body, Authentication auth) {
        return ok(teams.receptionByKey(sessionId, body.getOperationType(), body.getIdempotencyKey(), auth));
    }

    @PostMapping("/reception-operations/by-idempotency-key")
    public ResponseEntity<R<TeamViews.Reception>> creationByKey(@RequestBody TeamRequests.CreationLookup body, Authentication auth) {
        return ok(teams.creationByKey(body.getIdempotencyKey(), auth));
    }

    private static <T> ResponseEntity<R<T>> ok(T value) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(R.ok(value));
    }
}
