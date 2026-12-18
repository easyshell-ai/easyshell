package com.easyshell.server.ai.evidence;

import com.easyshell.server.ai.action.BusinessDrafts;
import com.easyshell.server.ai.activity.SiteRecords;
import com.easyshell.server.ai.context.AiMessageContextService;
import com.easyshell.server.ai.context.ChatExecutionMode;
import com.easyshell.server.ai.knowledge.KnowledgeSearchService;
import com.easyshell.server.ai.knowledge.SessionMaterials;
import com.easyshell.server.ai.knowledge.external.ConnectorService;
import com.easyshell.server.ai.model.entity.AiChatMessage;
import com.easyshell.server.ai.orchestrator.OrchestratorRequest;
import com.easyshell.server.ai.security.AiSessionAccess;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.hostsecurity.model.HostSecurityScanStatus;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;

/** Durable, ordered server cards. A draft has no assistant identity until the answer commits. */
@Service
@RequiredArgsConstructor
public class ChatEvidence {
    private static final Set<String> KINDS = Set.of("SITE", "DETAIL", "KNOWLEDGE", "BLOCK", "TRACE");
    private static final Set<String> ZONES = ZoneId.getAvailableZoneIds();
    private static final Set<String> DATED_BASES = Set.of("STARTED_IN_PERIOD", "ACTIVITY_IN_PERIOD", "AFFECTED_IN_PERIOD");
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final AiSessionAccess sessions;
    private final AiMessageContextService contexts;
    private final SiteRecords site;
    private final KnowledgeSearchService knowledge;
    private final SessionMaterials materials;
    private final ConnectorService connectors;
    private final BusinessDrafts drafts;

    public record Card(String kind, ObjectNode value) {}
    public record Response(List<Card> items) {}
    public record InferenceTrace(int iteration, List<String> provided, List<String> called,
                                 Map<String, String> reasons, long elapsedMs, int schemaBytes) {
        public InferenceTrace {
            provided = List.copyOf(provided);
            called = List.copyOf(called);
            reasons = Map.copyOf(reasons);
        }
    }
    public record PriorQuery(String domain, String basis, String period, String zone, String host,
                             Long generation, Long planId, Long probeId, String status,
                             String operatorFilter, Long operatorId) {}
    private record SiteCard(long actor, ObjectNode value) {}

    public boolean hasDraft(String sessionId, String runId) {
        return runId != null && !jdbc.queryForList("""
                SELECT id FROM ai_chat_evidence_ref WHERE session_id=? AND run_id=?
                    AND message_id IS NULL AND kind IN ('SITE','DETAIL','KNOWLEDGE','BLOCK')
                UNION ALL
                SELECT id FROM ai_chat_business_draft WHERE session_id=? AND run_id=? AND assistant_message_id IS NULL
                LIMIT 1
                """, Long.class, sessionId, runId, sessionId, runId).isEmpty();
    }

    public void record(OrchestratorRequest request, String kind, Object value) {
        var run = request.getRun();
        if (run == null || run.runId() == null || !KINDS.contains(kind)) return;
        boolean trace = "TRACE".equals(kind);
        boolean cancelled = run.isCancelled();
        // Only the frozen metadata of an admitted inference may settle after cancellation.
        if (cancelled && !(trace && value instanceof InferenceTrace)) return;
        if (!trace && (!request.isSiteInteractive() || !request.isEnableTools() || run.isDelegated())) return;
        if (trace && (cancelled || !request.isSiteInteractive() || run.isDelegated())) {
            var context = request.getToolContext();
            if (context == null || !context.sessionId().equals(run.sessionId())
                    || !context.sessionId().equals(request.getSessionId()) || !context.userId().equals(request.getUserId())) return;
        }
        var card = EvidenceProjection.snapshot(json.valueToTree(value), kind, request);
        jdbc.update("""
                INSERT INTO ai_chat_evidence_ref(session_id,run_id,user_id,kind,card_json)
                VALUES(?,?,?,?,?)
                """, request.getSessionId(), run.runId(), request.getUserId(), kind, card.toString());
    }

    /** Keep context append, assistant identity, and the displayed card order in one transaction. */
    @Transactional
    public AiChatMessage commit(OrchestratorRequest request, Supplier<AiChatMessage> save) {
        var message = save.get();
        var run = request.getRun();
        boolean complete = !run.isWaitingInput() && !run.isCancelled() && !run.isStoppedByUser()
                && !run.isFailed() && !run.reviewFacts().isInvalidated();
        bind(request.getSessionId(), run.runId(), message.getId(), complete);
        // A steer seals an intermediate segment. Only a separate, later answer can publish a form.
        Long sealed = run.lastPersistedAssistantMessageId();
        var resume = request.getResume();
        if (complete && run.runId() != null && !run.isDelegated() && request.getSubAgent() == null
                && request.isSiteInteractive() && request.isEnableTools() && !request.readOnlyTurn()
                && request.getExecutionMode() == ChatExecutionMode.BUILD && !request.isRelayChat() && !request.isOperationsStartup()
                && (resume == null || resume.subAgent() == null && "QUESTION".equals(resume.waitKind())
                    && "askUser".equals(resume.pendingToolName()) && resume.pendingAnswer() != null)
                && assistant(message) && message.getToolName() == null && request.getSessionId().equals(message.getSessionId())
                && (sealed == null || message.getId() > sealed)) {
            drafts.publish(request.getUserId(), request.getSessionId(), run.runId(), message.getId());
        }
        return message;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void bind(String sessionId, String runId, Long messageId, boolean complete) {
        if (runId == null || messageId == null) return;
        jdbc.update("""
                UPDATE ai_chat_evidence_ref SET message_id=?,answer_final=?,
                    turn_id=(SELECT turn_id FROM ai_chat_run_attempt WHERE session_id=? AND run_id=?)
                WHERE session_id=? AND run_id=? AND message_id IS NULL AND kind<>'FORM'
                """, messageId, complete, sessionId, runId, sessionId, runId);
    }

    /** Bare ordinals can refer to a list only when the preceding answer actually displayed one. */
    public boolean lastAnswerHasList(OrchestratorRequest request) {
        if (!request.isSiteInteractive() || !request.isEnableTools()
                || request.getRun() != null && request.getRun().isDelegated()) return false;
        var active = contexts.activeMessages(request.getSessionId(), request.getUserId());
        for (int i = active.size() - 1; i >= 0; i--) {
            var answer = active.get(i);
            if (!assistant(answer)) continue;
            return !jdbc.queryForList("""
                    SELECT 1 FROM ai_chat_evidence_ref
                    WHERE message_id=? AND kind='SITE' AND answer_final=TRUE LIMIT 1
                    """, Integer.class, answer.getId()).isEmpty();
        }
        return false;
    }

    /** Resolve against the active branch, including inherited answers, never against provider text or a cursor. */
    public String previousRef(OrchestratorRequest request, int ordinal) {
        return previousRef(request, ordinal, false);
    }

    public String previousRef(OrchestratorRequest request, int ordinal, boolean selfOnly) {
        if (ordinal < 1 || ordinal > 50) return null;
        String ref = null;
        for (var card : latestSites(request)) {
            var item = card.value().path("items").path(ordinal - 1);
            if (item.isMissingNode()) continue;
            if (selfOnly && (card.actor() != request.getUserId()
                    || !"ME".equals(card.value().path("operatorFilter").textValue()))) return null;
            String candidate = item.path("ref").textValue();
            if (candidate == null || candidate.contains("~") || ref != null && !ref.equals(candidate)) return null;
            ref = candidate;
        }
        return ref != null && visibleSite(request.getUserId(), ref) != null ? ref : null;
    }

    /** Return only criteria for a fresh authorized search, never historical results or paging state. */
    public PriorQuery previousQuery(OrchestratorRequest request) {
        PriorQuery previous = null;
        for (var stored : latestSites(request)) {
            var query = criteria(stored, request.getUserId());
            if (query == null || previous != null && !previous.equals(query)) return null;
            previous = query;
        }
        return previous;
    }

    private static PriorQuery criteria(SiteCard stored, long actor) {
        var card = stored.value();
        String basis = card.path("basis").asText();
        String zone = card.path("zone").asText();
        String operator = card.path("operatorFilter").textValue();
        if (!"SITE".equals(card.path("scope").textValue()) || !card.hasNonNull("domain")
                || !ZONES.contains(zone) || operator == null) return null;
        // A measured cohort may have missing metrics. Only its exact query can be continued.
        if ("PARTIAL".equals(card.path("coverage").textValue())) {
            if (card.path("missing").isEmpty()) return null;
        } else if (!"COMPLETE".equals(card.path("coverage").textValue()) || card.has("missing")) return null;
        // A shared fork must not silently reinterpret another operator's "ME".
        if ("ME".equals(operator) && stored.actor() != actor) return null;
        if ("SPECIFIC".equals(operator) != card.has("operatorId")
                || card.has("generation") && !card.has("host")) return null;
        try {
            Instant asOf = card.has("asOf") ? OffsetDateTime.parse(card.get("asOf").asText()).toInstant() : null;
            String period = null;
            if ("CURRENT".equals(basis)) {
                if (!"CURRENT".equals(card.path("periodKind").textValue())
                        || card.has("from") || card.has("toExclusive")) return null;
            } else {
                if (!DATED_BASES.contains(basis)) return null;
                period = calendarPeriod(card, ZoneId.of(zone), asOf);
                if (period == null) return null;
            }
            return new PriorQuery(card.get("domain").asText(), basis, period,
                    zone, card.path("host").asText("*"), number(card, "generation"),
                    number(card, "planId"), number(card, "probeId"), card.path("statusFilter").textValue(),
                    operator, number(card, "operatorId"));
        } catch (DateTimeException invalid) {
            return null;
        }
    }

    private static Long number(ObjectNode card, String key) {
        return card.hasNonNull(key) ? card.get(key).longValue() : null;
    }

    private static String calendarPeriod(ObjectNode card, ZoneId zone, Instant asOf) {
        String kind = card.path("periodKind").asText();
        if (!Set.of("TODAY", "YESTERDAY", "DATE", "RANGE").contains(kind)) return null;
        var from = OffsetDateTime.parse(card.path("from").asText()).toInstant();
        var to = OffsetDateTime.parse(card.path("toExclusive").asText()).toInstant();
        if (asOf != null && from.isAfter(asOf)) return null;
        var start = from.atZone(zone).toLocalDate();
        var end = to.atZone(zone).toLocalDate();
        long days = ChronoUnit.DAYS.between(start, end);
        if (start.getYear() < 1000 || end.getYear() > 9999 || days < 1 || days > 31 || days > 1 && !"RANGE".equals(kind)
                || !start.atStartOfDay(zone).toInstant().equals(from)
                || !end.atStartOfDay(zone).toInstant().equals(to)) return null;
        return "RANGE".equals(kind) ? start + ".." + end : start.toString();
    }

    private List<SiteCard> latestSites(OrchestratorRequest request) {
        if (!request.isSiteInteractive() || !request.isEnableTools()
                || request.getRun() != null && request.getRun().isDelegated()) return List.of();
        var active = contexts.activeMessages(request.getSessionId(), request.getUserId());
        for (int end = active.size(); end > 0; end -= 256) {
            var answers = active.subList(Math.max(0, end - 256), end).stream()
                    .filter(ChatEvidence::assistant).toList();
            if (answers.isEmpty()) continue;
            var groups = new HashMap<Long, List<SiteCard>>();
            var unfinished = new java.util.HashSet<Long>();
            new NamedParameterJdbcTemplate(jdbc).query("""
                    SELECT message_id,card_json,answer_final,user_id FROM ai_chat_evidence_ref
                    WHERE message_id IN (:ids) AND kind='SITE' ORDER BY id
                    """, Map.of("ids", answers.stream().map(AiChatMessage::getId).toList()), rs -> {
                if (!rs.getBoolean(3)) unfinished.add(rs.getLong(1));
                groups.computeIfAbsent(rs.getLong(1), ignored -> new ArrayList<>())
                        .add(new SiteCard(rs.getLong(4), stored(rs.getString(2), "SITE", false)));
            });
            for (int i = answers.size() - 1; i >= 0; i--) {
                var id = answers.get(i).getId();
                // A failed but visible newer list must not silently select an older answer.
                if (unfinished.contains(id)) return List.of();
                var lists = groups.get(id);
                if (lists != null) return lists;
            }
        }
        return List.of();
    }

    public Response read(String sessionId, Long messageId, String runId, Long actor) {
        sessions.requireReadable(sessionId, actor);
        if ((messageId == null) == (runId == null) || messageId != null && messageId < 1
                || runId != null && (runId.isBlank() || runId.length() > 64)) {
            throw new BusinessException(400, "Specify one messageId or runId");
        }
        var active = contexts.activeMessages(sessionId, actor);
        AiChatMessage subject = null;
        var cards = new ArrayList<Card>();
        var forms = new ArrayList<Long>();
        if (messageId != null) {
            subject = active.stream().filter(m -> messageId.equals(m.getId()))
                    .filter(m -> assistant(m) || submitted(m, sessionId)).findFirst()
                    .orElseThrow(() -> new BusinessException(404, "Answer unavailable"));
            if (submitted(subject, sessionId)) {
                var action = action(sessionId, subject, null, actor, active);
                return new Response(action == null ? List.of() : List.of(action));
            }
        }
        var ids = new java.util.HashSet<Long>();
        if (runId != null) active.stream().filter(ChatEvidence::assistant).filter(m -> sessionId.equals(m.getSessionId()))
                .forEach(m -> ids.add(m.getId()));
        String source = subject == null ? sessionId : subject.getSessionId();
        String locator = messageId == null ? "run_id=?" : "message_id=?";
        jdbc.query("""
                SELECT message_id,user_id,kind,card_json,id,session_id,run_id FROM ai_chat_evidence_ref
                WHERE session_id=? AND %s AND kind<>'ACTION' ORDER BY id
                """.formatted(locator), rs -> {
            Long id = rs.getObject(1, Long.class);
            boolean sameActor = actor.equals(rs.getLong(2));
            if (runId != null && (id == null ? !sameActor : !ids.contains(id))) return;
            if ("FORM".equals(rs.getString(3))) {
                if (sameActor && id != null && sessionId.equals(source) && sessionId.equals(rs.getString(6))
                        && (runId == null || runId.equals(rs.getString(7)))) forms.add(rs.getLong(5));
            } else {
                cards.add(card(rs.getString(3), rs.getString(4), sameActor));
            }
        }, source, runId == null ? messageId : runId);
        var titles = siteTitles(actor, cards);
        // One active context and origin per read. Share only display metadata or denial, never block content.
        var blocks = new HashMap<BlockProof, Optional<BlockLabel>>();
        var external = new HashMap<String, List<ObjectNode>>();
        for (var card : cards) {
            var value = card.value();
            switch (card.kind()) {
                case "SITE", "KNOWLEDGE" -> {
                    boolean records = "SITE".equals(card.kind());
                    var items = value.path("items");
                    int visible = 0;
                    for (var item : items) {
                        if (!(item instanceof ObjectNode row)) continue;
                        if (records) showSite(row, titles);
                        else showBlock(actor, sessionId, row, blocks, external);
                        if (!row.isEmpty()) visible++;
                    }
                    if (visible < items.size() || items.isEmpty() && value.at("/counts/total").asLong() > 0) {
                        if (!records && visible == 0) {
                            value.put("status", "UNAVAILABLE");
                            value.put("coverage", "UNAVAILABLE");
                        } else if (!"UNAVAILABLE".equals(value.path("coverage").textValue())) {
                            value.put("coverage", "PARTIAL");
                        }
                        value.remove("counts");
                        value.remove("hasMore");
                        if (visible == 0) {
                            value.remove("operationTargets");
                            value.remove("operationTargetCount");
                        }
                    }
                }
                case "DETAIL" -> showSite(value, titles);
                case "BLOCK" -> showBlock(actor, sessionId, value, blocks, external);
                case "TRACE" -> { }
                default -> throw new IllegalStateException("Invalid chat evidence kind");
            }
        }
        showConnectorNames(actor, external);
        for (long ref : forms) {
            var draft = drafts.evidence(actor, sessionId, ref);
            if (draft != null) cards.add(new Card("FORM", json.valueToTree(draft)));
        }
        var action = action(sessionId, subject, runId, actor, active);
        if (action != null) cards.add(action);
        return new Response(cards);
    }

    private static boolean submitted(AiChatMessage message, String sessionId) {
        return sessionId.equals(message.getSessionId()) && "user".equals(message.getRole())
                && message.getToolCallId() == null && message.getToolName() == null && message.getId() != null;
    }

    private record ScanAction(String key, long actor, String investigation, Long scanId, String targets,
                              long submittedId, String messageDigest, Long answerId, String runId, String sessionId) {}

    /** An original submission can outlive its cancelled attempt, even if no assistant row was saved. */
    private Card action(String sessionId, AiChatMessage subject, String runId, Long viewer, List<AiChatMessage> active) {
        if (subject != null && !sessionId.equals(subject.getSessionId())) return null;
        if (active.stream().noneMatch(m -> submitted(m, sessionId))) return null;
        String locator = runId != null ? "h.run_id=?" : assistant(subject) ? "a.assistant_message_id=?" : "h.message_id=?";
        // Keep the indexed joins, then reject collating-but-distinct identifiers on MySQL.
        var matches = jdbc.query("""
                SELECT x.action_id,x.actor_id,x.investigation_session_id,x.scan_id,x.targets_json,
                       h.message_id,h.message_digest,a.assistant_message_id,h.run_id,s.id
                FROM ai_chat_scan_action x
                JOIN ai_chat_human_turn h ON h.turn_id=x.turn_id AND h.session_id=x.session_id
                    AND h.actor_id=x.actor_id AND h.message_id=x.message_id AND h.submission_digest=x.submission_digest
                JOIN ai_chat_run_attempt a ON a.run_id=h.run_id AND a.turn_id=h.turn_id
                    AND a.session_id=h.session_id AND a.attempt_no=1
                JOIN ai_chat_turn t ON t.id=a.turn_id AND t.session_id=a.session_id AND t.user_id=h.actor_id
                JOIN ai_chat_session s ON s.id=t.session_id AND s.user_id=t.user_id
                LEFT JOIN ai_chat_run_snapshot r ON r.run_id=h.run_id
                WHERE x.session_id=? AND x.step_key='SECURITY_SCAN_1' AND x.actor_id>0
                    AND CAST(x.step_key AS BINARY(64))=CAST('SECURITY_SCAN_1' AS BINARY(64))
                    AND CAST(h.submission_digest AS BINARY(64))=CAST(x.submission_digest AS BINARY(64))
                    AND CAST(a.run_id AS BINARY(256))=CAST(h.run_id AS BINARY(256))
                    AND CAST(x.turn_id AS BINARY(256))=CAST(t.id AS BINARY(256))
                    AND CAST(h.turn_id AS BINARY(256))=CAST(t.id AS BINARY(256))
                    AND CAST(a.turn_id AS BINARY(256))=CAST(t.id AS BINARY(256))
                    AND CAST(x.session_id AS BINARY(256))=CAST(s.id AS BINARY(256))
                    AND CAST(h.session_id AS BINARY(256))=CAST(s.id AS BINARY(256))
                    AND CAST(a.session_id AS BINARY(256))=CAST(s.id AS BINARY(256))
                    AND CAST(t.session_id AS BINARY(256))=CAST(s.id AS BINARY(256))
                    AND (r.run_id IS NULL OR (r.run_order=h.run_order AND r.session_id=s.id
                        AND CAST(r.run_id AS BINARY(256))=CAST(h.run_id AS BINARY(256))
                        AND CAST(r.session_id AS BINARY(256))=CAST(s.id AS BINARY(256))
                        AND (r.assistant_message_id IS NULL OR r.assistant_message_id=a.assistant_message_id)))
                    AND NOT EXISTS (SELECT 1 FROM ai_chat_run_attempt other
                        WHERE other.session_id=a.session_id AND other.assistant_message_id=a.assistant_message_id
                            AND other.run_id<>a.run_id)
                    AND %s LIMIT 2
                """.formatted(locator), (rs, n) -> new ScanAction(rs.getString("action_id"), rs.getLong("actor_id"),
                rs.getString("investigation_session_id"), rs.getObject("scan_id", Long.class), rs.getString("targets_json"),
                rs.getLong("message_id"), rs.getString("message_digest"), rs.getObject("assistant_message_id", Long.class),
                rs.getString("run_id"), rs.getString("id")),
                sessionId, runId != null ? runId : subject.getId());
        if (matches.size() != 1) return null;
        var action = matches.get(0);
        if (!sessionId.equals(action.sessionId()) || runId != null && !runId.equals(action.runId())) return null;
        return inContext(action, active) ? new Card("ACTION", scan(action, viewer)) : null;
    }

    /** A later append may change the revision without displacing the question or its partial answer. */
    private static boolean inContext(ScanAction action, List<AiChatMessage> active) {
        boolean asked = false;
        for (var message : active) {
            if (!action.sessionId().equals(message.getSessionId())) continue;
            if (submitted(message, action.sessionId()) && message.getId() == action.submittedId()) {
                String content = message.getContent();
                if (content == null || !action.messageDigest().equals(sha256(content))) return false;
                if (action.answerId() == null) return true;
                asked = true;
            }
            if (asked && assistant(message) && message.getToolName() == null
                    && message.getId().equals(action.answerId())) return true;
        }
        return false;
    }

    /** The original actor/key is unique. A recorded scan ID further constrains it, never redirects it. */
    private ObjectNode scan(ScanAction action, long viewer) {
        var unknown = EvidenceProjection.scanAction(null, null, false);
        if (action.investigation().isBlank() || action.investigation().equals(action.sessionId())
                || !action.key().matches("[A-Za-z0-9._:-]{16,64}")) {
            return unknown;
        }
        ObjectNode expected;
        try {
            var targets = json.reader().with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY,
                    DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(action.targets());
            if (!(targets instanceof ObjectNode hosts) || hosts.isEmpty() || hosts.size() > 50) return unknown;
            expected = hosts;
        } catch (IOException invalid) {
            return unknown;
        }
        String digest = sha256(action.key());
        return jdbc.query("""
                SELECT s.id,s.status,s.ai_session_id,s.submission_key_digest,t.agent_id,t.generation
                FROM host_security_scan s
                JOIN ai_chat_session i ON i.id=s.ai_session_id AND i.user_id=s.actor_user_id
                JOIN host_security_scan_target t ON t.scan_id=s.id
                WHERE s.actor_user_id=? AND s.submission_key_digest=? AND s.ai_session_id=? AND s.scan_type='MANUAL'
                    AND CAST(i.id AS BINARY(256))=CAST(s.ai_session_id AS BINARY(256))
                    AND s.scheduled_task_id IS NULL AND s.occurrence_id IS NULL AND s.active_schedule_key IS NULL
                    AND (s.active_session_id IS NULL OR CAST(s.active_session_id AS BINARY(256))=CAST(s.ai_session_id AS BINARY(256)))
                    AND NOT EXISTS (SELECT 1 FROM ai_chat_scan_action other WHERE other.scan_id=s.id AND other.action_id<>?)
                LIMIT 51
                """, rs -> {
            if (!rs.next()) return unknown;
            long id = rs.getLong(1);
            if (action.scanId() != null && action.scanId() != id || !action.investigation().equals(rs.getString(3))
                    || !digest.equals(rs.getString(4))) return unknown;
            HostSecurityScanStatus status;
            try {
                status = HostSecurityScanStatus.valueOf(rs.getString(2));
            } catch (IllegalArgumentException invalid) {
                return unknown;
            }
            do {
                String host = rs.getString(5);
                var generation = expected.remove(host);
                if (rs.getLong(1) != id || host.isBlank() || !host.equals(host.trim())
                        || generation == null || !generation.isIntegralNumber()
                        || !generation.canConvertToLong() || generation.longValue() <= 0
                        || generation.longValue() != rs.getLong(6)) return unknown;
            } while (rs.next());
            return expected.isEmpty() ? EvidenceProjection.scanAction(id, status, action.actor() == viewer) : unknown;
        }, action.actor(), digest, action.investigation(), action.key());
    }

    private static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static boolean assistant(AiChatMessage message) {
        return "assistant".equals(message.getRole()) && message.getToolCallId() == null && message.getId() != null;
    }

    private Card card(String kind, String data, boolean sameActor) {
        return new Card(kind, stored(data, kind, sameActor));
    }

    private ObjectNode stored(String card, String kind, boolean sameActor) {
        try {
            var data = json.reader().with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY,
                    DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(card);
            if (data != null && data.isObject()) return EvidenceProjection.stored(data, kind, sameActor);
        } catch (IOException invalid) {
            // Keep an unavailable slot so a malformed newer list cannot select a different answer.
        }
        return json.createObjectNode();
    }

    private Map<String, Object> visibleSite(Long actor, String ref) {
        try {
            var result = site.read(actor, ref);
            return ref.equals(result.get("ref")) ? result : null;
        } catch (BusinessException denied) {
            if (denied.getCode() >= 500) throw denied;
            return null;
        }
    }

    private Map<String, String> siteTitles(Long actor, List<Card> cards) {
        var refs = new LinkedHashSet<String>();
        for (var card : cards) {
            if ("SITE".equals(card.kind())) {
                for (var row : card.value().path("items")) refs.add(row.path("ref").textValue());
            } else if ("DETAIL".equals(card.kind())) {
                refs.add(card.value().path("ref").textValue());
            }
        }
        refs.removeIf(ref -> ref == null || ref.indexOf('~') >= 0);
        var titles = new HashMap<String, String>();
        var batch = new LinkedHashSet<String>();
        for (var ref : refs) {
            batch.add(ref);
            if (batch.size() == SiteRecords.LABEL_BATCH_SIZE) {
                titles.putAll(site.visibleTitles(actor, Set.copyOf(batch)));
                batch.clear();
            }
        }
        if (!batch.isEmpty()) titles.putAll(site.visibleTitles(actor, batch));
        return titles;
    }

    private static void showSite(ObjectNode card, Map<String, String> titles) {
        if (!card.has("ref")) return; // Status-only detail cards do not identify a record.
        var title = titles.get(card.path("ref").textValue());
        if (title == null || title.isBlank()) card.removeAll(); // Keep the original ordinal as an unavailable slot.
        else card.put("title", title);
    }

    private record BlockProof(Long actor, String sessionId, String ref, String baseId, String connectorId, String revision) {}
    private record BlockLabel(String title, String source, String sessionId) {}

    private void showBlock(Long actor, String sessionId, ObjectNode card, Map<BlockProof, Optional<BlockLabel>> blocks,
                           Map<String, List<ObjectNode>> external) {
        String ref = card.path("blockRef").textValue();
        if (ref == null) return;
        if (!card.hasNonNull("revision")) {
            card.removeAll();
            return;
        }
        var proof = new BlockProof(actor, sessionId, ref, card.path("baseId").textValue(),
                card.path("connectorId").textValue(), card.get("revision").asText());
        var label = blocks.computeIfAbsent(proof, this::resolveBlock).orElse(null);
        if (label == null) {
            card.removeAll();
            return;
        }
        if (label.title() != null) card.put("title", label.title());
        if (label.source() != null) card.put("source", label.source());
        if (label.sessionId() != null) card.put("sessionId", label.sessionId());
        if (proof.connectorId() != null) external.computeIfAbsent(proof.connectorId(), key -> new ArrayList<>()).add(card);
    }

    private Optional<BlockLabel> resolveBlock(BlockProof proof) {
        try {
            boolean project = proof.ref().startsWith("project:");
            String connectorId = proof.connectorId();
            // External references are pinned to an actor and selection. CURRENT is a local cache read only.
            var current = project ? materials.read(proof.actor(), proof.sessionId(), proof.ref(), "CURRENT", null)
                    : knowledge.read(proof.actor(), proof.ref(), proof.baseId(), "CURRENT", null, connectorId);
            if (current == null || "UNAVAILABLE".equals(current.get("status")) || !proof.ref().equals(current.get("blockRef"))
                    || !proof.revision().equals(Objects.toString(current.get("revision"), null))) {
                return Optional.empty();
            }
            if (connectorId != null) {
                if (!connectorId.equals(current.get("connectorId")) || !"HIT".equals(current.getOrDefault("status", "HIT"))
                        || "UNAVAILABLE".equals(current.get("coverage"))
                        || !"external".equals(current.getOrDefault("source", "external"))) return Optional.empty();
                return Optional.of(new BlockLabel(null, "external", null));
            }
            return Optional.of(new BlockLabel(current.get("title") instanceof String title ? title : null,
                    current.get("source") instanceof String source ? source : null, project ? proof.sessionId() : null));
        } catch (BusinessException denied) {
            if (denied.getCode() >= 500) throw denied;
            return Optional.empty();
        }
    }

    /** Only reauthorized excerpts can receive the current published name for their exact selection. */
    private void showConnectorNames(long actor, Map<String, List<ObjectNode>> external) {
        if (external.isEmpty()) return;
        try {
            for (var connector : connectors.available(actor)) {
                var matches = external.get(connector.selection());
                String name = connector.name();
                if (matches == null || name == null || name.isBlank()) continue;
                matches.forEach(item -> item.put("connectorName", name));
            }
        } catch (BusinessException unavailable) {
            if (unavailable.getCode() >= 500) throw unavailable;
            // Publication can change between the cache check and this optional label lookup.
        }
    }
}
