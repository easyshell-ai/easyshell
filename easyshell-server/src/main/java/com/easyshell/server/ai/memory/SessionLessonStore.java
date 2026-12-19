package com.easyshell.server.ai.memory;

import com.easyshell.server.ai.context.AiMessageContextRepository;
import com.easyshell.server.ai.context.AiMessageContextService;
import com.easyshell.server.ai.context.ModelHistory;
import com.easyshell.server.ai.context.SessionMutationLease;
import com.easyshell.server.ai.experience.ExperienceLesson;
import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.model.entity.AiSessionSummary;
import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.ai.repository.AiSessionSummaryRepository;
import com.easyshell.server.ai.security.AiSessionAccess;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.ai.service.ChatMessageServerSegments;
import com.easyshell.server.common.time.StorageTime;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.*;
import java.util.function.Function;

import static com.easyshell.server.ai.experience.ExperienceLesson.digest;

/** The generation claim and publish each take the session lock. Inference holds neither lock. */
@Component
@RequiredArgsConstructor
class SessionLessonStore {
    private final JdbcTemplate jdbc;
    private final AiChatSessionRepository sessions;
    private final AiSessionSummaryRepository summaries;
    private final AiMessageContextService contexts;
    private final AiMessageContextRepository revisions;
    private final SessionMutationLease leases;
    private final PlatformTransactionManager manager;
    private final SensitiveDataFilter filter;
    private final ModelHistory modelHistory;
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final ObjectReader STORED_LESSON = JSON.readerFor(ExperienceLesson.class)
            .with(com.fasterxml.jackson.core.JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .withFeatures(DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
                    DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES, DeserializationFeature.FAIL_ON_NULL_CREATOR_PROPERTIES);
    private static final int SOURCE_BATCH = 256;

    record Claim(String sessionId, Long userId, String token, String digest, String previous, String input,
                 String repairStatus) {}
    private record State(String source, String summary, String requested, String token, LocalDateTime claimedAt,
                         String status, String sessionId, Long summaryId) {}
    private record Snapshot(long revision, long compaction, long last, int count, String digest, String input,
                            String repairStatus) {}
    private record Evidence(String reference, String repair) {}

    Claim begin(String id, Long owner, int minimum, int budget) {
        return locked(id, owner, session -> {
            AiSessionSummary previous = summary(id, owner);
            if (previous == null && Boolean.TRUE.equals(session.getSummaryGenerated())) return null; // Forgotten.
            State state = state(id);
            if (previous != null && (previous.getPinnedAt() != null || previous.getOriginSessionId() != null
                    || state != null && state.summary != null && !state.summary.equals(fingerprint(previous)))) {
                return null; // Pinned or manually revised.
            }
            Snapshot snapshot = snapshot(id, owner, budget);
            if (snapshot == null || snapshot.count < minimum) return null;
            if (state != null && (snapshot.digest.equals(state.source)
                    || snapshot.digest.equals(state.requested) && state.token != null
                    && state.claimedAt.isAfter(StorageTime.now().minusMinutes(15)))) return null;
            String token = UUID.randomUUID().toString();
            if (state == null) {
                jdbc.update("""
                        INSERT INTO ai_experience_source(session_id,requested_digest,state,claim_id,claimed_at)
                        VALUES (?,?,'RUNNING',?,CURRENT_TIMESTAMP(6))
                        """, id, snapshot.digest, token);
            } else {
                jdbc.update("""
                        UPDATE ai_experience_source SET requested_digest=?,state='RUNNING',claim_id=?,
                            claimed_at=CURRENT_TIMESTAMP(6) WHERE session_id=?
                        """, snapshot.digest, token, id);
            }
            return new Claim(id, owner, token, snapshot.digest, fingerprint(previous), snapshot.input,
                    snapshot.repairStatus);
        });
    }

    boolean publish(Claim claim, AiSessionSummary summary, List<ExperienceLesson> lessons) {
        return Boolean.TRUE.equals(locked(claim.sessionId, claim.userId, session -> {
            State state = state(claim.sessionId);
            if (state == null || !claim.token.equals(state.token)) return false;
            AiSessionSummary previous = summary(claim.sessionId, claim.userId);
            if (!Objects.equals(fingerprint(previous), claim.previous)
                    || previous == null && Boolean.TRUE.equals(session.getSummaryGenerated())
                    || previous != null && previous.getPinnedAt() != null) return false;
            Snapshot active = snapshot(claim.sessionId, claim.userId, 0);
            if (active == null || !claim.digest.equals(active.digest)) return false;
            if (previous != null) {
                summary.setId(previous.getId());
                summary.setCreatedAt(previous.getCreatedAt());
            }
            AiSessionSummary saved = summaries.saveAndFlush(summary);
            jdbc.update("DELETE FROM ai_experience_lesson WHERE summary_id=?", saved.getId());
            for (int i = 0; i < lessons.size(); i++) {
                jdbc.update("""
                        INSERT INTO ai_experience_lesson(summary_id,source_digest,ordinal,fields_json)
                        VALUES (?,?,?,?)
                        """, saved.getId(), claim.digest, i, json(lessons.get(i)));
            }
            int changed = jdbc.update("""
                    UPDATE ai_experience_source SET state='READY',claim_id=NULL,claimed_at=NULL,
                        source_digest=?,summary_id=?,summary_digest=?,context_revision=?,compaction_id=?,
                        last_message_id=?,generated_at=CURRENT_TIMESTAMP(6)
                    WHERE session_id=? AND claim_id=? AND requested_digest=?
                    """, claim.digest, saved.getId(), fingerprint(saved), active.revision, active.compaction,
                    active.last, claim.sessionId, claim.token, claim.digest);
            if (changed != 1) throw new IllegalStateException("Experience claim changed");
            session.setSummaryGenerated(true);
            sessions.save(session);
            return true;
        }));
    }

    void retry(Claim claim) {
        jdbc.update("""
                UPDATE ai_experience_source SET state='RETRY',claim_id=NULL,claimed_at=NULL
                 WHERE session_id=? AND claim_id=?
                """, claim.sessionId, claim.token);
    }

    private <T> T locked(String id, Long owner, Function<AiChatSession, T> work) {
        try (var ignored = leases.acquire(id)) {
            var transaction = new TransactionTemplate(manager);
            transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
            transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
            return transaction.execute(tx -> {
                var session = sessions.findByIdForUpdate(id).orElse(null);
                if (!AiSessionAccess.isLegacyWritable(session) || !owner.equals(session.getUserId())
                        || session.getParentSessionId() != null || session.getResourceAgentId() != null
                        || revisions.hasUnfinishedRun(id)) return null;
                return work.apply(session);
            });
        }
    }

    private AiSessionSummary summary(String id, Long owner) {
        var ids = jdbc.queryForList("SELECT id FROM ai_session_summary WHERE session_id=? FOR UPDATE", Long.class, id);
        if (ids.isEmpty()) return null;
        return summaries.findByIdAndUserId(ids.get(0), owner).orElseThrow();
    }

    private State state(String id) {
        return jdbc.query("""
                SELECT source_digest,summary_digest,requested_digest,claim_id,claimed_at,state,session_id,summary_id
                  FROM ai_experience_source WHERE session_id=?
                """, (rs, n) -> new State(rs.getString(1), rs.getString(2), rs.getString(3),
                rs.getString(4), rs.getObject(5, LocalDateTime.class), rs.getString(6), rs.getString(7),
                rs.getObject(8, Long.class)),
                id).stream().findFirst().orElse(null);
    }

    private static String fingerprint(AiSessionSummary summary) {
        if (summary == null) return null;
        return digest(json(Arrays.asList(summary.getId(), summary.getUserId(), summary.getSessionId(),
                summary.getOriginSessionId(), summary.getSummary(), summary.getKeyOperations(), summary.getOutcome(),
                summary.getHostsInvolved(), summary.getServicesInvolved(), summary.getTags())));
    }

    private static String json(Object value) {
        try {
            return JSON.writeValueAsString(value);
        } catch (JsonProcessingException invalid) {
            throw new IllegalStateException("Invalid experience data");
        }
    }

    private Snapshot snapshot(String id, Long owner, int budget) {
        var context = revisions.state(id);
        long revision = context.map(AiMessageContextRepository.State::revision).orElse(-1L);
        long checkpoint = jdbc.queryForObject("""
                SELECT COALESCE(MAX(id),0) FROM ai_chat_compaction WHERE session_id=? AND status='COMPLETED'
                """, Long.class, id);
        var messages = contexts.activeMessages(id, owner);
        var sources = new LinkedHashSet<String>();
        sources.add(id);
        for (var message : messages) {
            if (conversationRole(message.getRole())) sources.add(message.getSessionId());
        }
        if (sources.contains(null) || !eligibleSources(sources, owner)) return null;
        var excluded = modelHistory.excluded(messages);
        var versions = new ArrayList<String>();
        var input = new StringBuilder();
        long last = 0;
        int count = 0;
        for (var message : messages) {
            String role = message.getRole();
            if (!conversationRole(role)) continue;
            String source = message.getSessionId();
            var receipts = new ArrayList<String>();
            for (var segment : ChatMessageServerSegments.readServerSegments(message.getProcessData())) {
                if (!"tool".equals(segment.getKind())) continue;
                if ("pinExperience".equals(segment.getToolName())) return null;
                var outcome = segment.getToolOutcome();
                if ("assistant".equals(role) && outcome != null) {
                    receipts.add(outcome.toolName() + ":" + outcome.status());
                }
            }
            // The omission participates in both claim and publish digests. An older embedding or
            // lesson made from the unfiltered transcript can no longer pass ownerBlocks().
            last = message.getId();
            if (excluded.contains(last)) {
                versions.add(digest(json(List.of(source, last, "OMITTED_MATERIAL"))));
                continue;
            }
            count++;
            versions.add(digest(json(List.of(source, last, role, digest(message.getContent()), receipts))));
            if (budget > 0) {
                input.append('[').append(role).append(' ').append(last).append("] ")
                        .append(filter.filter(message.getContent())).append('\n');
                if (!receipts.isEmpty()) input.append("Recorded tools: ").append(receipts).append('\n');
                if (input.length() > 2L * budget) input.delete(budget, input.length() - budget);
            }
        }
        if (count == 0) return null;
        var evidence = evidence(id, owner);
        var version = digest(json(List.of(revision, checkpoint, versions, evidence)));
        String prompt = budget == 0 ? "" : bounded(input, evidence.reference, budget);
        return new Snapshot(revision, checkpoint, last, count, version, prompt, evidence.repair);
    }

    private static boolean conversationRole(String role) {
        return "user".equals(role) || "assistant".equals(role);
    }

    private boolean eligibleSources(Set<String> sources, Long owner) {
        var sql = new NamedParameterJdbcTemplate(jdbc);
        var ids = List.copyOf(sources);
        for (int start = 0; start < ids.size(); start += SOURCE_BATCH) {
            var batch = ids.subList(start, Math.min(start + SOURCE_BATCH, ids.size()));
            var eligible = sql.queryForList("""
                    SELECT s.id FROM ai_chat_session s WHERE s.id IN (:ids) AND s.user_id=:owner AND s.archived_at IS NULL
                     AND s.parent_session_id IS NULL AND s.resource_agent_id IS NULL
                     AND NOT EXISTS (SELECT 1 FROM ai_session_summary p WHERE p.origin_session_id=s.id)
                     AND NOT EXISTS (SELECT 1 FROM ai_chat_attachment f WHERE f.session_id=s.id AND f.message_id IS NOT NULL)
                    """, Map.of("ids", batch, "owner", owner), String.class);
            // A case-insensitive database match is not proof of the requested identity.
            if (!new HashSet<>(eligible).equals(new HashSet<>(batch))) return false;
        }
        return true;
    }

    private Evidence evidence(String id, Long owner) {
        return jdbc.query("""
                SELECT i.id,i.status,i.recovered_at,s.status,a.id,a.state,a.receipt_at
                  FROM ai_ops_incident i
                  JOIN ai_ops_start s ON s.incident_id=i.id AND s.session_id=i.session_id
                       AND s.plan_id=i.plan_id AND s.actor_id=i.actor_id
                  LEFT JOIN ai_ops_repair_attempt a ON a.incident_id=i.id AND a.actor_id=i.actor_id
                       AND a.plan_id=i.plan_id AND a.session_id=i.session_id
                       AND a.agent_id=i.agent_id AND a.generation=i.generation
                 WHERE i.session_id=? AND i.actor_id=? ORDER BY a.id DESC LIMIT 1
                """, (rs, n) -> new Evidence("Incident ops:" + rs.getLong(1) + " " + rs.getString(2)
                + "; recovery: " + StorageTime.iso(rs.getObject(3, LocalDateTime.class))
                + "; investigation: " + rs.getString(4) + "; latest repair: "
                + (rs.getObject(5) == null ? "none" : rs.getLong(5) + " " + rs.getString(6)
                + "; receipt: " + StorageTime.iso(rs.getObject(7, LocalDateTime.class))),
                rs.getString(6)), id, owner).stream().findFirst().orElse(new Evidence("", null));
    }

    static String bounded(StringBuilder conversation, String evidence, int budget) {
        String suffix = evidence.isEmpty() ? "" : "\n" + evidence.substring(0, Math.min(evidence.length(), budget / 3));
        int available = budget - suffix.length();
        if (conversation.length() <= available) return conversation + suffix;
        String gap = available > 48 ? "\n[earlier text omitted]\n" : "";
        int head = (available - gap.length()) / 5;
        int tail = conversation.length() - (available - gap.length() - head);
        if (head > 0 && Character.isHighSurrogate(conversation.charAt(head - 1))) head--;
        if (tail < conversation.length() && Character.isLowSurrogate(conversation.charAt(tail))) tail++;
        return conversation.substring(0, head) + gap + conversation.substring(tail) + suffix;
    }

    /** Eligibility hints only. The actual digest is rechecked both before inference and at publication. */
    List<String> changedAfter(Long owner, String after, int limit) {
        return candidates(owner, after, limit, false);
    }

    boolean changed(Long owner, String sessionId) {
        return !candidates(owner, sessionId, 1, true).isEmpty();
    }

    private List<String> candidates(Long owner, String key, int limit, boolean single) {
        return jdbc.queryForList("""
                SELECT s.id FROM ai_chat_session s
                  JOIN ai_session_summary m ON m.session_id=s.id AND m.user_id=s.user_id
                  LEFT JOIN ai_experience_source g ON g.session_id=s.id
                  LEFT JOIN ai_chat_context_state c ON c.session_id=s.id
                  LEFT JOIN ai_ops_incident i ON i.session_id=s.id AND i.actor_id=s.user_id
                 WHERE s.user_id=? AND s.id%s? AND s.archived_at IS NULL AND s.parent_session_id IS NULL
                   AND s.resource_agent_id IS NULL AND m.pinned_at IS NULL AND m.origin_session_id IS NULL
                   AND (g.state='RETRY' OR (g.state='RUNNING' AND g.claimed_at<?)
                     OR COALESCE(c.revision,-1)<>COALESCE(g.context_revision,-1)
                     OR EXISTS (SELECT 1 FROM ai_chat_compaction k WHERE k.session_id=s.id
                         AND k.status='COMPLETED' AND k.id>COALESCE(g.compaction_id,0)
                         AND (g.session_id IS NOT NULL OR k.updated_at>m.updated_at))
                     OR EXISTS (SELECT 1 FROM ai_chat_message x WHERE x.session_id=s.id
                         AND x.role IN ('assistant','user') AND
                         ((c.session_id IS NULL AND x.id>g.last_message_id)
                           OR x.updated_at>COALESCE(g.generated_at,m.updated_at)
                           OR x.created_at>COALESCE(g.generated_at,m.updated_at)))
                     OR i.updated_at>COALESCE(g.generated_at,m.updated_at)
                     OR EXISTS (SELECT 1 FROM ai_ops_repair_attempt a WHERE a.incident_id=i.id
                         AND (a.receipt_at>COALESCE(g.generated_at,m.updated_at)
                           OR a.checked_at>COALESCE(g.generated_at,m.updated_at)
                           OR a.created_at>COALESCE(g.generated_at,m.updated_at))))
                 ORDER BY s.id LIMIT ?
                """.formatted(single ? "=" : ">"), String.class, owner, key,
                StorageTime.now().minusMinutes(15), limit);
    }

    /** Search hints only. Never return candidate text or reuse this read for authorization. */
    Set<Long> textCandidates(Long owner, List<AiSessionSummary> page, List<String> terms) {
        var rows = new HashMap<Long, AiSessionSummary>();
        for (var row : page) {
            if (owner.equals(row.getUserId()) && row.getPinnedAt() == null && row.getOriginSessionId() == null
                    && row.getSummary() != null) rows.put(row.getId(), row);
        }
        if (rows.isEmpty()) return Set.of();
        var matches = new HashSet<Long>();
        var rejected = new HashSet<Long>();
        new NamedParameterJdbcTemplate(jdbc).query("""
                SELECT m.id,m.session_id,g.session_id AS generated_session_id,l.fields_json
                  FROM ai_session_summary m
                  LEFT JOIN ai_experience_source g ON g.session_id=m.session_id
                  LEFT JOIN ai_experience_lesson l ON l.summary_id=m.id AND l.source_digest=g.source_digest
                 WHERE m.user_id=:owner AND m.id IN (:ids) AND m.pinned_at IS NULL AND m.origin_session_id IS NULL
                   AND (g.session_id IS NULL OR (g.state='READY' AND g.summary_id=m.id))
                """, Map.of("owner", owner, "ids", rows.keySet()), (RowCallbackHandler) rs -> {
            long id = rs.getLong("id");
            var row = rows.get(id);
            if (rejected.contains(id) || !row.getSessionId().equals(rs.getString("session_id"))) return;
            String fields = rs.getString("fields_json");
            String block = fields == null ? summaryBlock(row, rs.getString("generated_session_id") == null)
                    : lessonBlock(row.getSessionId(), fields);
            // A malformed sibling invalidates even a match already seen for this summary.
            if (block == null) {
                rejected.add(id);
                matches.remove(id);
            } else if (matchesText(block, terms)) {
                matches.add(id);
            }
        });
        return matches;
    }

    static boolean matchesText(String block, List<String> terms) {
        String lower = block.toLowerCase(Locale.ROOT);
        return terms.stream().anyMatch(lower::contains);
    }

    private static String summaryBlock(AiSessionSummary row, boolean legacy) {
        return new ExperienceLesson(legacy ? "Legacy session summary" : "Session summary", row.getHostsInvolved(),
                row.getSummary(), "", "", "", row.getOutcome(), "Unverified", List.of()).markdown(row.getSessionId());
    }

    private static String lessonBlock(String id, String fields) {
        try {
            ExperienceLesson lesson = STORED_LESSON.readValue(fields);
            if (lesson == null || lesson.tags() == null || lesson.tags().stream().anyMatch(Objects::isNull)) return null;
            return lesson.markdown("Session summary (unverified): " + id);
        } catch (JsonProcessingException invalid) {
            return null;
        }
    }

    /** Private retrieval revalidates the source, not the vector store's stale document or text. */
    List<String> ownerBlocks(AiSessionSummary row) {
        if (row.getPinnedAt() != null || row.getOriginSessionId() != null || row.getSummary() == null) return List.of();
        var current = summaries.findByIdAndUserId(row.getId(), row.getUserId()).orElse(null);
        String expected = fingerprint(row);
        if (current == null || current.getPinnedAt() != null || !expected.equals(fingerprint(current))) {
            return List.of();
        }
        String id = row.getSessionId();
        State state = state(id);
        if (state == null) {
            if (!eligibleSources(Set.of(id), row.getUserId()) || revisions.hasChangedHistory(id)
                    || changed(row.getUserId(), id)
                    || !modelHistory.excluded(contexts.activeMessages(id, row.getUserId())).isEmpty()) return List.of();
            return List.of(summaryBlock(row, true));
        }
        if (!id.equals(state.sessionId) || !row.getId().equals(state.summaryId)
                || !expected.equals(state.summary) || !"READY".equals(state.status)) return List.of();
        Snapshot active = snapshot(id, row.getUserId(), 0);
        if (active == null || !active.digest.equals(state.source)) return List.of();
        var blocks = jdbc.query("""
                SELECT fields_json,source_digest FROM ai_experience_lesson
                 WHERE summary_id=? AND source_digest=? ORDER BY ordinal
                """, (rs, n) -> {
            if (!active.digest.equals(rs.getString(2))) return null;
            return lessonBlock(id, rs.getString(1));
        }, row.getId(), active.digest);
        if (blocks.stream().anyMatch(Objects::isNull)) return List.of();
        return blocks.isEmpty() ? List.of(summaryBlock(row, false)) : blocks;
    }
}
