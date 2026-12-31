package com.easyshell.server.ai.service;

import com.easyshell.server.ai.context.AiMessageContextRepository;
import com.easyshell.server.ai.model.entity.AiChatMessage;
import com.easyshell.server.ai.orchestrator.ContinuationPayload;
import com.easyshell.server.ai.security.AiSessionAccess;
import com.easyshell.server.common.exception.BusinessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import java.util.HashSet;
import java.util.List;
import java.util.Map;

/** The suspended attempt can inherit its turn's inputs, never its session's latest message. */
record ResumeHistory(List<AiChatMessage> active, AiChatService.HistoryScope scope, Map<Long, AiChatMessage> steers,
                     boolean investigationRetry) {
    private record Input(long id, ChatInputs.Kind kind, String ref, boolean bound) {
        String role() { return kind == ChatInputs.Kind.REPORT ? AiChatMessage.BACKGROUND : "user"; }
    }

    static ResumeHistory read(JdbcTemplate jdbc, AiSessionAccess access, AiChatContinuationService.Row row,
                              ChatSessionLinks links, String parent, ContinuationPayload payload) {
        var session = row.sessionId();
        var inputs = inputs(jdbc, row);
        var first = inputs.get(0);
        var scan = links.scan();
        // Older first attempts can lack source_ref. InvestigationHandoff already proves the exact scan and turn.
        boolean sourceMatches = switch (first.kind) {
            case SCAN_MANUAL -> scan != null && scan.taskId() == null
                    && (first.ref == null || Long.toString(scan.scanId()).equals(first.ref));
            case SCAN_RETRY -> scan != null && scan.taskId() == null && first.ref != null && !first.ref.isBlank();
            case SCAN_TIMER, SCAN_IMMEDIATE -> scan != null && scan.taskId() != null
                    && (first.ref == null || scan.occurrenceId().equals(first.ref));
            default -> scan == null;
        };
        if (!sourceMatches || scan != null && (scan.actorId() != row.userId() || payload.selectedMcpId() != null
                || payload.selectedKnowledgeBaseId() != null)) throw unavailable();
        boolean generation = links.generation() != null;
        boolean review = first.kind == ChatInputs.Kind.REVIEW || first.kind == ChatInputs.Kind.OPS_FOLLOW_UP;
        // An implicit follow-up in the original investigation loads its conversation at admission.
        // Detached reviews and explicit read-only reviews must not inherit that history.
        var saved = payload.turnState();
        boolean followUp = review && links.operations() != null && links.operations().incidentId() != null
                && links.operations().actorId() == row.userId() && saved != null && saved.siteInteractive()
                && !saved.reviewOnly() && saved.incidentRef() == null && links.equals(saved.links());
        boolean isolated = generation || review && !followUp;
        if (generation != (first.kind == ChatInputs.Kind.FINDING_GENERATION)
                || generation && !Long.toString(links.generation().findingId()).equals(first.ref)
                || review && (first.ref == null || !first.ref.equals(links.incidentRef()))
                || links.reviewRef() != null && !review
                || (parent != null) != (first.kind == ChatInputs.Kind.DELEGATION)
                || parent != null && !parent.equals(first.ref)
                || (isolated || parent != null) && inputs.size() != 1) throw unavailable();

        var active = prefix(jdbc, session, inputs, isolated, parent != null);
        int start = active.size() - inputs.size();
        if (start < 0) throw unavailable();
        var sources = new HashSet<String>();
        for (int i = 0; i < active.size(); i++) {
            var message = active.get(i);
            if (!session.equals(message.getSessionId())) {
                if (i >= start || parent != null || isolated) throw unavailable();
                if (sources.add(message.getSessionId())) access.requireReadable(message.getSessionId(), row.userId());
            }
            if (i >= start) {
                var input = inputs.get(i - start);
                if (input.id != message.getId() || !input.role().equals(message.getRole())
                        || message.getToolCallId() != null) throw unavailable();
            }
        }
        verifyKeys(payload, active, start);
        if (generation) active.get(0).setContent(AiChatService.generationTask(links.generation()));
        var scope = parent != null ? AiChatService.HistoryScope.CHILD : isolated ? AiChatService.HistoryScope.TASK
                : scan != null ? AiChatService.HistoryScope.INVESTIGATION
                : first.bound ? AiChatService.HistoryScope.BOUND : AiChatService.HistoryScope.GLOBAL;
        var steers = active.subList(start + 1, active.size()).stream().collect(
                java.util.stream.Collectors.toUnmodifiableMap(AiChatMessage::getId, message -> message));
        return new ResumeHistory(active.subList(0, start + 1), scope, steers, first.kind == ChatInputs.Kind.SCAN_RETRY);
    }

    private static List<Input> inputs(JdbcTemplate jdbc, AiChatContinuationService.Row row) {
        var session = row.sessionId();
        var inputs = jdbc.query("""
                SELECT a.attempt_no,i.message_id,i.input_kind,i.delivery,i.source_ref,
                       i.session_id,i.run_id,a.run_id AS attempt_id,w.run_id AS suspended_id,i.execution_user_id,
                       s.resource_agent_id
                FROM ai_chat_run_attempt w
                JOIN ai_chat_session s ON s.id=w.session_id
                JOIN ai_chat_continuation c ON c.suspended_run_id=w.run_id AND c.session_id=w.session_id
                JOIN ai_chat_turn t ON t.id=w.turn_id AND t.session_id=w.session_id AND t.active_run_id=w.run_id
                JOIN ai_chat_run_attempt a ON a.turn_id=t.id AND a.session_id=t.session_id AND a.attempt_no<=w.attempt_no
                JOIN ai_chat_input i ON i.run_id=a.run_id AND i.message_id IS NOT NULL
                WHERE w.run_id=? AND t.session_id=? AND t.user_id=? AND c.id=? AND c.user_id=t.user_id
                  AND i.created_at<=c.created_at
                ORDER BY a.attempt_no,i.id
                """, (rs, n) -> {
            String delivery = rs.getString("delivery");
            if (!session.equals(rs.getString("session_id")) || row.userId() != rs.getLong("execution_user_id")
                    || !row.suspendedRunId().equals(rs.getString("suspended_id"))
                    || !rs.getString("attempt_id").equals(rs.getString("run_id"))
                    || rs.getLong("message_id") <= 0) throw unavailable();
            var kind = ChatInputs.Kind.valueOf(rs.getString("input_kind"));
            if (n == 0) {
                if (rs.getInt("attempt_no") != 1 || !("DIRECT".equals(delivery) || "QUEUE".equals(delivery))) {
                    throw unavailable();
                }
            } else if (!"STEER".equals(delivery) || kind != ChatInputs.Kind.CHAT && kind != ChatInputs.Kind.REPORT) {
                throw unavailable();
            }
            return new Input(rs.getLong("message_id"), kind, rs.getString("source_ref"),
                    rs.getString("resource_agent_id") != null);
        }, row.suspendedRunId(), session, row.userId(), row.id());
        if (inputs.isEmpty()) throw unavailable();
        return inputs;
    }

    private static List<AiChatMessage> prefix(JdbcTemplate jdbc, String session, List<Input> inputs,
                                              boolean isolated, boolean child) {
        // A steer may follow a sealed assistant segment. That segment belongs to the suspended
        // exchange, not the historical prefix. Only independently admitted inputs can follow it.
        var ids = inputs.stream().map(Input::id).toList();
        var state = new AiMessageContextRepository(jdbc).state(session);
        if (state.isPresent() && !session.equals(state.get().sessionId())) throw unavailable();
        String source = state.isPresent() ? """
                FROM ai_chat_context_entry e JOIN ai_chat_message m
                  ON m.id=e.source_message_id AND m.session_id=e.source_session_id
                WHERE e.session_id=:session AND e.revision=:revision
                """ : " FROM ai_chat_message m WHERE m.session_id=:session";
        String bounds = isolated ? " AND m.id=:first" : " AND (m.id<=:first OR m.id IN (:inputs))";
        if (state.isPresent() && (isolated || child)) bounds += " AND m.session_id=:session";
        String order = state.isPresent() ? " ORDER BY e.ordinal" : " ORDER BY m.created_at,m.id";
        return new NamedParameterJdbcTemplate(jdbc).query("""
                SELECT m.id,m.session_id,m.role,m.content,m.created_at,m.tool_call_id,m.tool_name,m.process_data
                """ + source + bounds + order, Map.of("session", session, "first", ids.get(0), "inputs", ids,
                "revision", state.map(AiMessageContextRepository.State::revision).orElse(0L)), (rs, n) -> {
            var message = new AiChatMessage();
            message.setId(rs.getLong("id"));
            message.setSessionId(rs.getString("session_id"));
            if (state.isEmpty() && !session.equals(message.getSessionId())) throw unavailable();
            message.setRole(rs.getString("role"));
            message.setContent(rs.getString("content"));
            message.setCreatedAt(rs.getObject("created_at", java.time.LocalDateTime.class));
            message.setToolCallId(rs.getString("tool_call_id"));
            message.setToolName(rs.getString("tool_name"));
            message.setProcessData(rs.getString("process_data"));
            return message;
        });
    }

    private static void verifyKeys(ContinuationPayload payload, List<AiChatMessage> active, int start) {
        // Old payloads have no user keys. The ledger still proves the boundary; prose proves nothing.
        int next = 0;
        boolean keyed = false;
        boolean admitted = false;
        boolean exchange = false;
        int steers = 0;
        for (var stored : payload.messages()) {
            if ("assistant".equals(stored.role()) && !stored.toolCalls().isEmpty()) exchange = true;
            Long id = stored.historyId();
            if (id == null) {
                if (AiChatMessage.BACKGROUND.equals(stored.role()) || exchange && "user".equals(stored.role())) {
                    throw unavailable();
                }
                continue;
            }
            keyed |= stored.userMessageId() != null;
            while (next < active.size() && !active.get(next).getId().equals(id)) next++;
            if (next == active.size() || !stored.role().equals(active.get(next).getRole())
                    || next <= start && exchange || next > start && stored.attachmentMessageId() != null
                    || stored.attachmentMessageId() != null && !stored.attachmentMessageId().equals(id)) throw unavailable();
            admitted |= next == start;
            if (next > start) steers++;
            next++;
        }
        if (keyed && !admitted || steers != active.size() - start - 1) throw unavailable();
    }

    private static BusinessException unavailable() {
        return new BusinessException(409, "CONTINUATION_HISTORY_UNAVAILABLE");
    }
}
