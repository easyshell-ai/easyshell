package com.easyshell.server.service.classification;

import com.easyshell.server.model.vo.ClassificationPreviewVO.Decision;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JavaType;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.easyshell.server.service.classification.RuleModels.*;

@Repository
public class RuleRepository {
    private static final String OPEN_BATCH = "status IN ('QUEUED','SYNCING','APPLYING')";
    private final JdbcTemplate jdbc;
    private final NamedParameterJdbcTemplate named;
    private final ObjectMapper json;
    private final JavaType fieldValuesType;

    public RuleRepository(JdbcTemplate jdbc, ObjectMapper json) {
        this.jdbc = jdbc;
        this.named = new NamedParameterJdbcTemplate(jdbc);
        this.json = json;
        this.fieldValuesType = json.getTypeFactory().constructMapType(LinkedHashMap.class, String.class, Object.class);
    }

    public Current findCurrent(long clusterId) {
        return first(jdbc.query("SELECT * FROM cluster_rule_current WHERE cluster_id=?",
                (rs, row) -> mapCurrent(rs), clusterId));
    }

    public Version findVersion(long clusterId, long ruleVersion) {
        return first(jdbc.query("SELECT * FROM cluster_rule_version WHERE cluster_id=? AND rule_version=?",
                (rs, row) -> mapVersion(rs), clusterId, ruleVersion));
    }

    private static Current mapCurrent(ResultSet rs) throws SQLException {
        return new Current(rs.getLong("cluster_id"), rs.getLong("rule_version"), rs.getLong("executor_id"),
                RuleStatus.valueOf(rs.getString("status")), rs.getString("reason"), rs.getLong("pause_epoch"),
                instant(rs, "next_refresh_at"));
    }

    private Version mapVersion(ResultSet rs) throws SQLException {
        JsonNode stored = decode(rs.getString("rule_json"), JsonNode.class);
        boolean storedFactsOnly = stored.has("storedFactsRule");
        JsonNode rule = storedFactsOnly ? stored.get("storedFactsRule") : stored;
        return new Version(rs.getLong("cluster_id"), rs.getLong("rule_version"), rs.getString("name"),
                rs.getString("description"), decode(rule, RuleNode.class),
                decode(rs.getString("schedule_json"), Schedule.class), decodeFields(rs.getString("auto_add_field_values_json")),
                rs.getLong("created_by"), instant(rs, "created_at"), storedFactsOnly);
    }

    record CurrentVersion(Current current, Version version) {}

    Page<CurrentVersion> currentVersions(int page, int size) {
        // Keep a broken current pointer on its page so the service can reject it.
        var items = jdbc.query("""
                SELECT c.*, v.rule_version AS matched_version, v.name, v.description, v.rule_json,
                       v.schedule_json, v.auto_add_field_values_json, v.created_by, v.created_at
                FROM cluster_rule_current c LEFT JOIN cluster_rule_version v
                    ON v.cluster_id=c.cluster_id AND v.rule_version=c.rule_version
                ORDER BY c.cluster_id LIMIT ? OFFSET ?
                """, (rs, row) -> new CurrentVersion(mapCurrent(rs),
                rs.getObject("matched_version") == null ? null : mapVersion(rs)), size, offset(page, size));
        long total = jdbc.queryForObject("SELECT COUNT(*) FROM cluster_rule_current", Long.class);
        return new Page<>(items, page, size, total);
    }

    Map<Long, Integer> visibleMemberCounts(Collection<Long> clusterIds, Set<String> visible) {
        if (clusterIds.isEmpty() || visible.isEmpty()) return Map.of();
        Map<Long, Integer> counts = new LinkedHashMap<>();
        named.query("SELECT cluster_id,agent_id FROM cluster_agent WHERE cluster_id IN (:ids)",
                Map.of("ids", clusterIds), rs -> {
            // Match the ACL's exact identifiers even under case-insensitive database collations.
            if (visible.contains(rs.getString("agent_id"))) counts.merge(rs.getLong("cluster_id"), 1, Integer::sum);
        });
        return counts;
    }

    public Map<Long, Summary> summaries(Collection<Long> clusterIds) {
        if (clusterIds.isEmpty()) return Map.of();
        return named.query("""
                SELECT c.cluster_id, c.status, c.reason, c.next_refresh_at, v.schedule_json
                FROM cluster_rule_current c JOIN cluster_rule_version v
                ON c.cluster_id=v.cluster_id AND c.rule_version=v.rule_version
                WHERE c.cluster_id IN (:ids)
                """, Map.of("ids", clusterIds), rs -> {
            Map<Long, Summary> result = new LinkedHashMap<>();
            while (rs.next()) {
                result.put(rs.getLong("cluster_id"), new Summary("RULE", RuleStatus.valueOf(rs.getString("status")),
                        decode(rs.getString("schedule_json"), Schedule.class), instant(rs, "next_refresh_at"),
                        rs.getString("reason")));
            }
            return result;
        });
    }

    public List<String> pinnedAgentIds(long clusterId) {
        return jdbc.queryForList("SELECT agent_id FROM cluster_rule_pin WHERE cluster_id=?", String.class, clusterId);
    }

    public void insertVersion(Version version) {
        // A distinct envelope records the evaluation policy in the immutable rule. Older
        // workers cannot mistake this envelope for a rule that authorizes collecting facts.
        Object stored = version.storedFactsOnly() ? new StoredFactsRule(version.rule()) : version.rule();
        jdbc.update("""
                INSERT INTO cluster_rule_version (cluster_id,rule_version,name,description,rule_json,schedule_json,
                 auto_add_field_values_json,created_by,created_at) VALUES (?,?,?,?,?,?,?,?,?)
                """, version.clusterId(), version.ruleVersion(), version.name(), version.description(),
                encode(stored), encode(version.schedule()), encode(version.autoAddFieldValues()),
                version.createdBy(), timestamp(version.createdAt()));
    }

    public void insertCurrent(Current current) {
        jdbc.update("""
                INSERT INTO cluster_rule_current (cluster_id,rule_version,executor_id,status,reason,pause_epoch,next_refresh_at)
                VALUES (?,?,?,?,?,?,?)
                """, current.clusterId(), current.ruleVersion(), current.executorId(), current.status().name(),
                current.reason(), current.pauseEpoch(), timestamp(current.nextRefreshAt()));
    }

    /** Caller holds the parent cluster lock. */
    public void updateCurrent(Current current) {
        int changed = jdbc.update("""
                UPDATE cluster_rule_current SET rule_version=?,executor_id=?,status=?,reason=?,pause_epoch=?,next_refresh_at=?
                WHERE cluster_id=?
                """, current.ruleVersion(), current.executorId(), current.status().name(), current.reason(),
                current.pauseEpoch(), timestamp(current.nextRefreshAt()), current.clusterId());
        if (changed != 1) throw new IllegalStateException("Missing current cluster rule");
    }

    public Batch findBatch(long clusterId, long batchId) {
        return first(jdbc.query("SELECT * FROM cluster_rule_batch WHERE cluster_id=? AND id=?",
                BATCH_MAPPER, clusterId, batchId));
    }

    public Batch activeBatch(long clusterId, long version, long pauseEpoch) {
        return first(jdbc.query("SELECT * FROM cluster_rule_batch WHERE cluster_id=? AND rule_version=?"
                        + " AND pause_epoch=? AND " + OPEN_BATCH + " ORDER BY id LIMIT 1",
                BATCH_MAPPER, clusterId, version, pauseEpoch));
    }

    public Batch latestSuccessfulBatch(long clusterId) {
        return first(jdbc.query("""
                SELECT * FROM cluster_rule_batch WHERE cluster_id=? AND status='APPLIED' ORDER BY id DESC LIMIT 1
                """, BATCH_MAPPER, clusterId));
    }

    public Page<BatchView> batches(long clusterId, int page, int size) {
        long total = jdbc.queryForObject("SELECT COUNT(*) FROM cluster_rule_batch WHERE cluster_id=?", Long.class, clusterId);
        List<BatchView> items = jdbc.query("""
                SELECT * FROM cluster_rule_batch WHERE cluster_id=? ORDER BY id DESC LIMIT ? OFFSET ?
                """, BATCH_MAPPER, clusterId, size, offset(page, size)).stream().map(BatchView::from).toList();
        return new Page<>(items, page, size, total);
    }

    public Page<HostResult> batchHosts(long batchId, int page, int size) {
        // Persisted facts from a retired or rotated identity must not be exposed as current host evidence.
        String rows = """
                FROM cluster_rule_batch_target t
                JOIN host_identity i ON i.agent_id=t.agent_id AND i.generation=t.generation AND i.active=1
                JOIN agent a ON a.id=i.agent_id
                WHERE t.batch_id=? AND t.impact IS NOT NULL
                """;
        long total = jdbc.queryForObject("SELECT COUNT(*) " + rows, Long.class, batchId);
        return new Page<>(jdbc.query("SELECT t.* " + rows + " ORDER BY t.agent_id LIMIT ? OFFSET ?",
                HOST_MAPPER, batchId, size, offset(page, size)), page, size, total);
    }

    /** Caller holds the parent cluster lock. The schedule slot is null for non-scheduled triggers. */
    public long insertBatch(long clusterId, long version, long pauseEpoch, long executorId, Trigger trigger,
                            Instant now, Instant scheduledFor, Long retryOfBatchId, Long requestedBy) {
        return generated("""
                INSERT INTO cluster_rule_batch (cluster_id,rule_version,pause_epoch,executor_id,trigger_type,
                 status,queued_at,scheduled_for,retry_of_batch_id,requested_by) VALUES (?,?,?,?,?,'QUEUED',?,?,?,?)
                """, clusterId, version, pauseEpoch, executorId, trigger.name(), timestamp(now),
                timestamp(scheduledFor), retryOfBatchId, requestedBy);
    }

    public void finishOpenBatches(long clusterId, BatchStatus status, String reason, Instant now) {
        if (status != BatchStatus.CANCELLED && status != BatchStatus.SUPERSEDED) {
            throw new IllegalArgumentException("Invalid batch cancellation state");
        }
        jdbc.update("""
                UPDATE cluster_rule_batch SET status=?,reason=?,finished_at=?,lease_token=NULL,lease_until=NULL
                WHERE cluster_id=? AND
                """ + OPEN_BATCH, status.name(), reason, timestamp(now), clusterId);
    }

    public void insertPreview(StoredPreview stored, List<HostResult> hosts) {
        Preview view = stored.view();
        Counts counts = view.counts();
        Object draft = stored.aiOnly() ? new AiDraft(stored.draft()) : stored.draft();
        jdbc.update("""
                INSERT INTO cluster_rule_preview (id,cluster_id,actor_id,draft_json,fingerprint,scope_fingerprint,membership_revision,
                 evaluated_at,expires_at,next_refresh_at,references_json,count_add,count_remove,count_retain,count_unknown)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """, view.previewId(), stored.clusterId(), stored.actorId(), encode(draft), stored.fingerprint(),
                stored.scopeFingerprint(), view.membershipRevision(), timestamp(view.evaluatedAt()), timestamp(view.expiresAt()),
                timestamp(view.nextRefreshAt()), encode(view.taskReferences()), counts.add(), counts.remove(),
                counts.retain(), counts.unknown());
        jdbc.batchUpdate("""
                INSERT INTO cluster_rule_preview_host (preview_id,agent_id,generation,hostname,member_before,
                 pinned,decision,impact,reason,source,observed_at) VALUES (?,?,?,?,?,?,?,?,?,?,?)
                """, hosts, 200, (ps, host) -> {
            ps.setString(1, view.previewId());
            ps.setString(2, host.agentId());
            ps.setLong(3, host.generation());
            ps.setString(4, host.hostname());
            ps.setBoolean(5, host.member());
            ps.setBoolean(6, host.fixed());
            ps.setString(7, host.decision().name());
            ps.setString(8, host.impact().name());
            ps.setString(9, host.reason());
            ps.setString(10, host.source());
            ps.setTimestamp(11, timestamp(host.observedAt()));
        });
    }

    public StoredPreview preview(String id, long actorId, boolean lock) {
        return first(jdbc.query("SELECT * FROM cluster_rule_preview WHERE id=? AND actor_id=?"
                + (lock ? " FOR UPDATE" : ""), (rs, row) -> {
            Long resultBatchId = nullableLong(rs, "result_batch_id");
            Published result = resultBatchId == null ? null : new Published(rs.getLong("result_cluster_id"),
                    rs.getLong("result_rule_version"), resultBatchId);
            Preview view = new Preview(rs.getString("id"), instant(rs, "expires_at"), instant(rs, "evaluated_at"),
                    counts(rs), rs.getLong("membership_revision"), instant(rs, "next_refresh_at"),
                    decode(rs.getString("references_json"), TaskReferences.class));
            JsonNode stored = decode(rs.getString("draft_json"), JsonNode.class);
            boolean aiOnly = stored.has("aiDraft");
            JsonNode draft = aiOnly ? stored.get("aiDraft") : stored;
            return new StoredPreview(nullableLong(rs, "cluster_id"), rs.getLong("actor_id"),
                    decode(draft, Draft.class), rs.getString("fingerprint"),
                    rs.getString("scope_fingerprint"), view, result, aiOnly);
        }, id, actorId));
    }

    public Page<HostResult> previewHosts(String id, Impact impact, int page, int size) {
        String rows = """
                FROM cluster_rule_preview_host h
                JOIN host_identity i ON i.agent_id=h.agent_id AND i.generation=h.generation AND i.active=1
                JOIN agent a ON a.id=i.agent_id
                WHERE h.preview_id=? AND h.impact=?
                """;
        long total = jdbc.queryForObject("SELECT COUNT(*) " + rows, Long.class, id, impact.name());
        return new Page<>(jdbc.query("SELECT h.* " + rows + " ORDER BY h.agent_id LIMIT ? OFFSET ?",
                HOST_MAPPER, id, impact.name(), size, offset(page, size)), page, size, total);
    }

    public void consumePreview(String id, long actorId, Published result) {
        int changed = jdbc.update("""
                UPDATE cluster_rule_preview SET result_cluster_id=?,result_rule_version=?,result_batch_id=?
                WHERE id=? AND actor_id=? AND result_batch_id IS NULL
                """, result.clusterId(), result.ruleVersion(), result.batchId(), id, actorId);
        if (changed != 1) throw new IllegalStateException("Cluster rule approval was not recorded");
    }

    long generated(String sql, Object... args) {
        var key = new GeneratedKeyHolder();
        jdbc.update(connection -> {
            var ps = connection.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS);
            for (int i = 0; i < args.length; i++) ps.setObject(i + 1, args[i]);
            return ps;
        }, key);
        Number id = key.getKey();
        if (id == null) throw new IllegalStateException("Missing generated cluster rule key");
        return id.longValue();
    }

    String encode(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException failure) {
            throw new IllegalStateException("Cannot serialize cluster rule data", failure);
        }
    }

    <T> T decode(String value, Class<T> type) {
        try {
            return json.readValue(value, type);
        } catch (JsonProcessingException failure) {
            throw new IllegalStateException("Cannot read cluster rule data", failure);
        }
    }

    private Map<String, Object> decodeFields(String value) throws SQLException {
        try {
            return json.readValue(value, fieldValuesType);
        } catch (JsonProcessingException failure) {
            throw new IllegalStateException("Cannot read cluster rule field values", failure);
        }
    }

    private <T> T decode(JsonNode value, Class<T> type) {
        try {
            return json.treeToValue(value, type);
        } catch (JsonProcessingException failure) {
            throw new IllegalStateException("Cannot read cluster rule data", failure);
        }
    }

    private record StoredFactsRule(@JsonProperty("storedFactsRule") RuleNode storedFactsRule) {}
    private record AiDraft(@JsonProperty("aiDraft") Draft aiDraft) {}

    private static Counts counts(ResultSet rs) throws SQLException {
        int add = rs.getInt("count_add");
        if (rs.wasNull()) return null;
        return new Counts(add, rs.getInt("count_remove"), rs.getInt("count_retain"), rs.getInt("count_unknown"));
    }

    private static final RowMapper<Batch> BATCH_MAPPER = (rs, row) -> new Batch(rs.getLong("id"),
            rs.getLong("cluster_id"), rs.getLong("rule_version"), rs.getLong("pause_epoch"), rs.getLong("executor_id"),
            Trigger.valueOf(rs.getString("trigger_type")), BatchStatus.valueOf(rs.getString("status")),
            rs.getString("reason"), instant(rs, "queued_at"), instant(rs, "scheduled_for"),
            nullableLong(rs, "retry_of_batch_id"), nullableLong(rs, "requested_by"), rs.getString("lease_token"),
            instant(rs, "lease_until"), instant(rs, "deadline_at"), instant(rs, "finished_at"),
            nullableLong(rs, "membership_revision"), counts(rs));

    private static final RowMapper<HostResult> HOST_MAPPER = (rs, row) -> new HostResult(
            rs.getString("agent_id"), rs.getString("hostname"), rs.getLong("generation"), rs.getBoolean("member_before"),
            rs.getBoolean("pinned"), Decision.valueOf(rs.getString("decision")), Impact.valueOf(rs.getString("impact")),
            rs.getString("reason"), rs.getString("source"), instant(rs, "observed_at"));

    private static long offset(int page, int size) {
        return (page - 1L) * size;
    }

    private static <T> T first(List<T> values) {
        return values.isEmpty() ? null : values.get(0);
    }

    static Timestamp timestamp(Instant value) {
        return value == null ? null : Timestamp.from(value);
    }

    static Instant instant(ResultSet rs, String column) throws SQLException {
        Timestamp value = rs.getTimestamp(column);
        return value == null ? null : value.toInstant();
    }

    private static Long nullableLong(ResultSet rs, String column) throws SQLException {
        long value = rs.getLong(column);
        return rs.wasNull() ? null : value;
    }
}
