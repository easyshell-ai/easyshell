package com.easyshell.server.ai.team.execution;

import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.team.entity.*;
import com.easyshell.server.ai.team.service.TeamDigests;
import com.easyshell.server.ai.team.service.TeamFailure;
import com.easyshell.server.security.LiteUserAccess;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.persistence.EntityManager;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.*;
import java.util.*;

/** History never depends on model enablement, live resource qualification or creator ownership. */
@Service
@Transactional(readOnly = true)
public class TeamExecutionQueries {
    private final EntityManager em;
    private final LiteUserAccess users;
    private final TeamDigests digests;
    private final ObjectMapper json;
    public TeamExecutionQueries(EntityManager em, LiteUserAccess users, TeamDigests digests, ObjectMapper json) {
        this.em = em; this.users = users; this.digests = digests; this.json = json;
    }

    public TeamExecutionViews.Page<TeamExecutionViews.Work> works(String session, String topic, int limit,
                                                                 String cursor, Authentication auth) {
        history(session, auth);
        if (limit < 1 || limit > 100) throw new TeamFailure(400, "INVALID_LIMIT");
        if (topic != null) {
            var t = em.find(AiTeamTopic.class, topic);
            if (t == null || !session.equals(t.getSessionId())) throw new TeamFailure(404, "TOPIC_NOT_FOUND");
        }
        Position p = cursor == null ? new Position(session, topic, LocalDateTime.now(ZoneOffset.UTC), null, null)
                : decode(cursor, session, topic);
        String query = "select w from AiTeamWorkItem w where w.sessionId=:s and w.createdAt<=:high"
                + (topic == null ? "" : " and w.topicId=:topic")
                + (p.lastTime() == null ? "" : " and (w.createdAt>:lastTime or (w.createdAt=:lastTime and w.id>:lastId))")
                + " order by w.createdAt asc,w.id asc";
        var q = em.createQuery(query, AiTeamWorkItem.class).setParameter("s", session).setParameter("high", p.high());
        if (topic != null) q.setParameter("topic", topic);
        if (p.lastTime() != null) q.setParameter("lastTime", p.lastTime()).setParameter("lastId", p.lastId());
        var rows = q.setMaxResults(limit + 1).getResultList();
        boolean more = rows.size() > limit;
        var selected = rows.subList(0, Math.min(rows.size(), limit));
        String next = null;
        if (more) {
            var last = selected.get(selected.size() - 1);
            next = encode(new Position(session, topic, p.high(), last.getCreatedAt(), last.getId()));
        }
        var over = overReservation(session, selected);
        return new TeamExecutionViews.Page<>(selected.stream().map(w -> view(w, over.contains(w.getId()))).toList(), next, more);
    }

    public TeamExecutionViews.Work work(String session, String work, Authentication auth) {
        history(session, auth);
        var w = requireWork(session, work);
        return view(w, overReservation(session, List.of(w)).contains(w.getId()));
    }
    /** Server-only cancellation routing; the write service rechecks the locked ledger. */
    public CancellationTarget cancellationTarget(String session, String id, Authentication auth) {
        history(session, auth);
        var w = requireWork(session, id);
        if (w.getParentWorkItemId() != null || !w.getId().equals(w.getRootWorkItemId()))
            throw new TeamFailure(409, "ROOT_WORK_REQUIRED");
        return new CancellationTarget(w.getTopicId(), w.getExecutionPlan(), w.getCancellationGeneration());
    }
    public record CancellationTarget(String topicId, TeamTypes.ExecutionPlan plan, long generation) {}
    public TeamExecutionViews.Run run(String session, String work, String run, Authentication auth) {
        history(session, auth); requireWork(session, work);
        var r = requireRun(session, work, run);
        return new TeamExecutionViews.Run(r.getId(), r.getWorkItemId(), text(r.getAttempt()), r.getState(), r.getOutcome(),
                text(r.getRevision()), instant(r.getStartedAt()), instant(r.getFinishedAt()));
    }
    public TeamExecutionViews.Call call(String session, String work, String run, String call, Authentication auth) {
        history(session, auth); var w = requireWork(session, work); var r = requireRun(session, work, run);
        var c = em.find(AiTeamCall.class, call);
        if (c == null || !session.equals(c.getSessionId()) || !work.equals(c.getWorkItemId()) || !run.equals(c.getRunId())
                || !w.getTopicId().equals(c.getTopicId()) || !r.getTopicId().equals(c.getTopicId())) throw new TeamFailure(404, "CALL_NOT_FOUND");
        return new TeamExecutionViews.Call(c.getId(), c.getRunId(), c.getWorkItemId(), c.getCallKind(), c.getStatus(),
                text(c.getRevision()), c.getUsageStatus(), c.getSettlementState(), text(c.getReservedTokens()),
                text(c.getSettledTokens()), text(c.getUsageRevision()), instant(c.getStartedAt()), instant(c.getFinishedAt()));
    }
    private void history(String session, Authentication auth) {
        users.requireActive(auth);
        if (em.find(AiChatSession.class, session) == null) throw new TeamFailure(404, "SESSION_NOT_FOUND");
    }
    private AiTeamWorkItem requireWork(String session, String id) {
        var w = em.find(AiTeamWorkItem.class, id);
        if (w == null || !session.equals(w.getSessionId())) throw new TeamFailure(404, "WORK_ITEM_NOT_FOUND");
        var topic = em.find(AiTeamTopic.class, w.getTopicId());
        if (topic == null || !session.equals(topic.getSessionId())) throw new TeamFailure(404, "TOPIC_NOT_FOUND");
        return w;
    }
    private AiTeamRun requireRun(String session, String work, String id) {
        var r = em.find(AiTeamRun.class, id); var w = requireWork(session, work);
        if (r == null || !session.equals(r.getSessionId()) || !work.equals(r.getWorkItemId())
                || !w.getTopicId().equals(r.getTopicId())) throw new TeamFailure(404, "RUN_NOT_FOUND");
        return r;
    }
    private Set<String> overReservation(String session, List<AiTeamWorkItem> works) {
        var roots = works.stream().filter(TeamExecutionQueries::isRoot).map(AiTeamWorkItem::getId).toList();
        if (roots.isEmpty()) return Set.of();
        return new HashSet<>(em.createQuery("select distinct root.id from AiTeamWorkItem root, AiTeamWorkItem child, AiTeamCall c "
                + "where root.id in :roots and root.sessionId=:s and child.sessionId=root.sessionId "
                + "and child.topicId=root.topicId and child.rootWorkItemId=root.id "
                + "and c.workItemId=child.id and c.sessionId=child.sessionId and c.topicId=child.topicId "
                + "and root.budgetMode=:mode and child.budgetMode=:mode "
                + "and c.callKind=:kind and c.usageStatus=:usage and c.settledTokens>c.reservedTokens", String.class)
                .setParameter("roots", roots).setParameter("s", session)
                .setParameter("kind", TeamTypes.CallKind.MODEL).setParameter("usage", TeamTypes.UsageStatus.REPORTED)
                .setParameter("mode", com.easyshell.server.ai.team.model.TeamBudgetMode.STRICT)
                .getResultList());
    }
    private static boolean isRoot(AiTeamWorkItem w) {
        return w.getParentWorkItemId() == null && w.getId() != null && w.getId().equals(w.getRootWorkItemId());
    }
    private static TeamExecutionViews.Work view(AiTeamWorkItem w, boolean over) {
        return new TeamExecutionViews.Work(w.getId(), w.getSessionId(), w.getTopicId(), w.getState(), w.getOutcome(),
                text(w.getRevision()), w.getActiveRunId(), text(w.getCallsAdmittedTotal()), text(w.getReservedTokens()),
                text(w.getConsumedTokens()), instant(w.getCreatedAt()), instant(w.getDeadlineAt()),
                isRoot(w), over, w.getBudgetMode());
    }
    public record Position(String sessionId, String topicId, LocalDateTime high, LocalDateTime lastTime, String lastId) {}
    private String encode(Position p) {
        try {
            String body = Base64.getUrlEncoder().withoutPadding().encodeToString(json.writeValueAsBytes(p));
            return body + "." + digests.request("EXECUTION_CURSOR", p.sessionId(), body, 1);
        } catch (Exception e) { throw new TeamFailure(503, "CURSOR_UNAVAILABLE"); }
    }
    private Position decode(String cursor, String session, String topic) {
        try {
            if (cursor.length() > 4096) throw new IllegalArgumentException();
            String[] parts = cursor.split("\\.", -1);
            if (parts.length != 2 || !MessageDigest.isEqual(parts[1].getBytes(StandardCharsets.US_ASCII),
                    digests.request("EXECUTION_CURSOR", session, parts[0], 1).getBytes(StandardCharsets.US_ASCII))) throw new IllegalArgumentException();
            var p = json.readValue(Base64.getUrlDecoder().decode(parts[0]), Position.class);
            if (!session.equals(p.sessionId()) || !Objects.equals(topic, p.topicId()) || p.high() == null
                    || p.lastTime() == null || p.lastId() == null || p.lastTime().isAfter(p.high())) throw new IllegalArgumentException();
            return p;
        } catch (TeamFailure e) { throw e; }
        catch (Exception e) { throw new TeamFailure(400, "INVALID_CURSOR"); }
    }
    private static String text(Object value) { return value == null ? null : value.toString(); }
    private static Instant instant(LocalDateTime value) { return value == null ? null : value.toInstant(ZoneOffset.UTC); }
}
