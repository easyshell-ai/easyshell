package com.easyshell.server.ai.service;

import com.easyshell.server.ai.model.dto.AiChatRequest;
import com.easyshell.server.common.exception.BusinessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.*;

/** Read-only multi-model analysis lanes; fusion is a new judged run, never a dispatch grant. */
@Service
public class MultiRunService {
    private static final int MAX_LANES = 5;
    private static final int MAX_MESSAGE = 60_000;

    private final JdbcTemplate jdbc;
    private final AiChatRuns runs;
    private final AiChatSubmissionService submissions;
    private final AiChatService chat;

    public MultiRunService(JdbcTemplate jdbc, AiChatRuns runs, AiChatSubmissionService submissions,
            AiChatService chat) {
        this.jdbc = jdbc;
        this.runs = runs;
        this.submissions = submissions;
        this.chat = chat;
    }

    public record LaneSpec(String provider, String model, String agentKey) { }
    public record StartRequest(String message, Long workspaceClusterId, List<LaneSpec> lanes) { }
    public record LaneView(String id, int index, String provider, String model, String agentKey,
                           String sessionId, String runId, String state, String status, String error,
                           boolean finalized, String content) { }
    public record GroupView(String id, String message, String executionMode, String state,
                            String fusionSessionId, String fusionRunId, String createdAt,
                            List<LaneView> lanes) { }
    private record GroupRow(String id, long userId, String message, String executionMode, String state,
                            String fusionSessionId, String fusionRunId, LocalDateTime createdAt) { }
    private record LaneRow(String id, String groupId, int index, String provider, String model,
                           String agentKey, String sessionId, String runId, String state, String error) { }

    public GroupView start(StartRequest request, Long userId, String sourceIp) {
        if (request == null || request.message() == null || request.message().isBlank())
            throw new BusinessException(400, "MULTIRUN_MESSAGE_REQUIRED");
        String message = request.message().trim();
        if (message.length() > MAX_MESSAGE) throw new BusinessException(400, "MULTIRUN_MESSAGE_TOO_LARGE");
        List<LaneSpec> specs = request.lanes() == null ? List.of() : request.lanes();
        if (specs.size() < 2 || specs.size() > MAX_LANES)
            throw new BusinessException(400, "MULTIRUN_LANES_REQUIRED");
        String groupId = UUID.randomUUID().toString();
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        jdbc.update("INSERT INTO ai_multirun_group(id,user_id,message,execution_mode,state,created_at,updated_at) "
                + "VALUES(?,?,?,'PLAN','RUNNING',?,?)", groupId, userId, message, now, now);
        boolean partial = false;
        for (int index = 0; index < specs.size(); index++) {
            LaneSpec spec = specs.get(index);
            AiChatRequest lane = new AiChatRequest();
            lane.setMessage(message);
            lane.setWorkspaceClusterId(request.workspaceClusterId());
            lane.setProvider(spec.provider());
            lane.setModel(spec.model());
            lane.setAgentKey(spec.agentKey());
            lane.setExecutionMode(com.easyshell.server.ai.context.ChatExecutionMode.PLAN);
            lane.setEnableTools(false);
            String laneId = UUID.randomUUID().toString();
            try {
                var result = submissions.submit(lane, userId, "multirun:" + groupId + ":" + index, sourceIp);
                String state = "ASSOCIATED".equals(result.status()) ? "RUNNING" : "UNKNOWN";
                partial |= !"ASSOCIATED".equals(result.status());
                jdbc.update("INSERT INTO ai_multirun_lane(id,group_id,lane_index,provider,model,agent_key,"
                                + "session_id,run_id,state,created_at,updated_at) VALUES(?,?,?,?,?,?,?,?,?,?,?)",
                        laneId, groupId, index, spec.provider(), spec.model(), spec.agentKey(),
                        result.sessionId() == null ? "" : result.sessionId(),
                        result.runId() == null ? "" : result.runId(), state, now, now);
            } catch (RuntimeException failure) {
                partial = true;
                jdbc.update("INSERT INTO ai_multirun_lane(id,group_id,lane_index,provider,model,agent_key,"
                                + "session_id,run_id,state,error,created_at,updated_at) VALUES(?,?,?,?,?,?,'','','FAILED',?,?,?)",
                        laneId, groupId, index, spec.provider(), spec.model(), spec.agentKey(),
                        safe(failure.getMessage()), now, now);
            }
        }
        if (partial) jdbc.update("UPDATE ai_multirun_group SET state='PARTIAL',updated_at=? WHERE id=?",
                LocalDateTime.now(ZoneOffset.UTC), groupId);
        return view(groupId, userId);
    }

    public List<GroupView> list(Long userId) {
        return jdbc.query("SELECT * FROM ai_multirun_group WHERE user_id=? ORDER BY created_at DESC LIMIT 20",
                        (rs, n) -> group(rs), userId)
                .stream().map(row -> view(row, rows(row.id()))).toList();
    }

    public GroupView get(String groupId, Long userId) { return view(groupId, userId); }

    public GroupView stop(String groupId, Long userId) {
        GroupRow group = group(groupId, userId);
        for (LaneRow lane : rows(group.id())) {
            if (lane.runId() == null || lane.runId().isBlank()) continue;
            try { chat.stopRun(lane.runId(), userId); } catch (RuntimeException ignored) { }
        }
        jdbc.update("UPDATE ai_multirun_group SET state='STOPPED',updated_at=? WHERE id=?",
                LocalDateTime.now(ZoneOffset.UTC), group.id());
        return view(group.id(), userId);
    }

    public GroupView fuse(String groupId, Long userId, String sourceIp) {
        GroupRow group = group(groupId, userId);
        if (group.fusionRunId() != null && !group.fusionRunId().isBlank()) return view(group.id(), userId);
        List<LaneRow> lanes = rows(group.id());
        List<String> answers = new ArrayList<>();
        LaneSpec judge = null;
        for (LaneRow lane : lanes) {
            if (lane.runId() == null || lane.runId().isBlank()) continue;
            var snapshot = runs.latest(lane.sessionId());
            if (snapshot != null && !snapshot.finalized())
                throw new BusinessException(409, "MULTIRUN_LANES_UNSETTLED");
            if (snapshot != null && "COMPLETED".equals(snapshot.status())) {
                answers.add("Lane " + (lane.index() + 1) + " (" + lane.provider() + "/" + lane.model() + "):\n"
                        + snapshot.content());
                if (judge == null) judge = new LaneSpec(lane.provider(), lane.model(), lane.agentKey());
            }
        }
        if (answers.isEmpty()) throw new BusinessException(409, "MULTIRUN_NO_COMPLETED_LANES");
        String prompt = "Fuse the following independent analyses into one consolidated answer. "
                + "Preserve disagreements and uncertainty. Do not claim any host operation was executed. "
                + "Original question:\n" + group.message() + "\n\n" + String.join("\n\n", answers);
        AiChatRequest request = new AiChatRequest();
        request.setMessage(prompt);
        if (judge != null) { request.setProvider(judge.provider()); request.setModel(judge.model()); request.setAgentKey(judge.agentKey()); }
        request.setExecutionMode(com.easyshell.server.ai.context.ChatExecutionMode.PLAN);
        request.setEnableTools(false);
        jdbc.update("UPDATE ai_multirun_group SET state='FUSING',updated_at=? WHERE id=?",
                LocalDateTime.now(ZoneOffset.UTC), group.id());
        var result = submissions.submit(request, userId, "multirun-fusion:" + group.id(), sourceIp);
        if (!"ASSOCIATED".equals(result.status()))
            throw new BusinessException(409, "MULTIRUN_FUSION_UNKNOWN");
        jdbc.update("UPDATE ai_multirun_group SET state='FUSED',fusion_session_id=?,fusion_run_id=?,updated_at=? "
                        + "WHERE id=?", result.sessionId(), result.runId(), LocalDateTime.now(ZoneOffset.UTC), group.id());
        return view(group.id(), userId);
    }

    private GroupView view(String groupId, Long userId) {
        return view(group(groupId, userId), rows(groupId));
    }

    private GroupView view(GroupRow group, List<LaneRow> lanes) {
        List<LaneView> laneViews = new ArrayList<>();
        boolean active = false, anyCompleted = false, anyFailed = false;
        for (LaneRow lane : lanes) {
            var snapshot = lane.sessionId() == null || lane.sessionId().isBlank()
                    ? null : runs.latest(lane.sessionId());
            String state = lane.state();
            String status = snapshot == null ? "UNKNOWN" : snapshot.status();
            boolean finalized = snapshot != null && snapshot.finalized();
            if ((snapshot != null && !finalized) || (snapshot == null && "RUNNING".equals(lane.state()))) {
                active = true; state = "RUNNING";
            } else if (snapshot != null && "COMPLETED".equals(status)) { anyCompleted = true; state = "COMPLETED"; }
            else if (snapshot != null && !"UNKNOWN".equals(status)) { anyFailed = true; state = "FAILED"; }
            else if ("UNKNOWN".equals(state) || "FAILED".equals(state)) anyFailed = true;
            laneViews.add(new LaneView(lane.id(), lane.index(), lane.provider(), lane.model(), lane.agentKey(),
                    lane.sessionId(), lane.runId(), state, status, lane.error(), finalized,
                    snapshot == null ? null : snapshot.content()));
        }
        String state;
        if ("STOPPED".equals(group.state()) || "FUSED".equals(group.state())) state = group.state();
        else if (active) state = "RUNNING";
        else if (group.fusionRunId() != null) state = "FUSED";
        else if (anyCompleted && anyFailed) state = "PARTIAL";
        else if (anyCompleted) state = "READY";
        else state = "PARTIAL";
        return new GroupView(group.id(), group.message(), group.executionMode(), state,
                group.fusionSessionId(), group.fusionRunId(), group.createdAt().toString(), laneViews);
    }

    private GroupRow group(String id, Long userId) {
        List<GroupRow> rows = jdbc.query("SELECT * FROM ai_multirun_group WHERE id=?",
                (rs, n) -> group(rs), id);
        if (rows.isEmpty() || !Objects.equals(rows.get(0).userId(), userId))
            throw new BusinessException(404, "MULTIRUN_NOT_FOUND");
        return rows.get(0);
    }

    private List<LaneRow> rows(String groupId) {
        return jdbc.query("SELECT * FROM ai_multirun_lane WHERE group_id=? ORDER BY lane_index",
                (rs, n) -> new LaneRow(rs.getString(1), rs.getString(2), rs.getInt(3), rs.getString(4),
                        rs.getString(5), rs.getString(6), rs.getString(7), rs.getString(8),
                        rs.getString(9), rs.getString(10)), groupId);
    }

    private GroupRow group(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new GroupRow(rs.getString("id"), rs.getLong("user_id"), rs.getString("message"),
                rs.getString("execution_mode"), rs.getString("state"), rs.getString("fusion_session_id"),
                rs.getString("fusion_run_id"), rs.getTimestamp("created_at").toLocalDateTime());
    }

    private static String safe(String value) {
        return value == null ? "Lane failed" : value.substring(0, Math.min(500, value.length()));
    }
}
