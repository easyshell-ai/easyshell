package com.easyshell.server.ai.knowledge.external;

import com.easyshell.server.ai.knowledge.external.ConnectorFormat.Mapping;
import com.easyshell.server.common.exception.BusinessException;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.List;

@Repository
class ConnectorStore {
    record Config(String name, String description, String type, String endpoint, String datasetId,
                  String auth, Mapping mapping) { }

    record Row(String id, long owner, long version, Config config, @JsonIgnore String sealed, boolean attested,
               boolean enabled, boolean automatic, List<String> terms, long probe, boolean trialPassed,
               LocalDateTime lastTrialAt, Long latencyMs, String failure, int failures, long retryAfterMs) {
        @Override public String toString() { return "Connector[" + id + ":" + version + "]"; }
    }

    record Published(String selection, String name, String description, boolean automatic, List<String> terms) { }

    private static final String SELECT = """
            SELECT id,owner_user_id,version,name,description,connector_type,endpoint,dataset_id,auth_mode,
                   sealed_secret,mapping_json,shared_dataset,model_use,enabled,automatic,allowed_terms,
                   probe_sequence,trial_passed,last_trial_at,latency_ms,failure,consecutive_failures,retry_after_ms
            FROM ai_knowledge_connector
            """;

    // Check both accounts against durable state, including on the transport worker thread.
    private static final String VISIBLE = """
            FROM ai_knowledge_connector c
            JOIN sys_user owner_account ON owner_account.id=c.owner_user_id AND owner_account.status=1
            JOIN sys_user actor ON actor.id=? AND actor.status=1
            WHERE c.shared_dataset=1 AND c.model_use=1
            """;

    private final JdbcTemplate jdbc;
    private final ObjectMapper json;

    ConnectorStore(JdbcTemplate jdbc, ObjectMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    boolean active(long actor) {
        return actor > 0 && jdbc.queryForObject("SELECT COUNT(*) FROM sys_user WHERE id=? AND status=1",
                Integer.class, actor) == 1;
    }

    List<Row> owned(long actor) {
        return jdbc.query(SELECT + " WHERE owner_user_id=? ORDER BY updated_at DESC,id", this::row, actor);
    }

    List<Published> published(long actor) {
        return jdbc.query("SELECT c.id,c.version,c.name,c.description,c.automatic,c.allowed_terms "
                        + VISIBLE + " AND c.enabled=1 ORDER BY c.name,c.id",
                (rs, n) -> new Published(rs.getString("id") + ":" + rs.getLong("version"),
                        rs.getString("name"), rs.getString("description"), rs.getBoolean("automatic"), terms(rs)),
                actor);
    }

    boolean current(long actor, String id, long version, Long probe, long allowedAtMs) {
        String sql = "SELECT COUNT(*) " + VISIBLE + " AND c.id=? AND c.version=? AND c.retry_after_ms<=?";
        if (probe == null) {
            return jdbc.queryForObject(sql + " AND c.enabled=1", Integer.class, actor, id, version, allowedAtMs) == 1;
        }
        return jdbc.queryForObject(sql + " AND c.owner_user_id=? AND c.probe_sequence=?", Integer.class,
                actor, id, version, allowedAtMs, actor, probe) == 1;
    }

    Row find(String id, boolean lock) {
        return jdbc.query(SELECT + " WHERE id=?" + (lock ? " FOR UPDATE" : ""), this::row, id)
                .stream().findFirst().orElse(null);
    }

    void insert(String id, long owner, Config config, String sealed) {
        jdbc.update("""
                INSERT INTO ai_knowledge_connector(id,owner_user_id,version,name,description,connector_type,
                    endpoint,dataset_id,auth_mode,sealed_secret,mapping_json,shared_dataset,model_use)
                VALUES(?,?,1,?,?,?,?,?,?,?,?,1,1)
                """, id, owner, config.name(), config.description(), config.type(), config.endpoint(),
                config.datasetId(), config.auth(), sealed, encode(config.mapping()));
    }

    void replace(Row previous, Config config, String sealed) {
        changed(jdbc.update("""
                UPDATE ai_knowledge_connector SET version=version+1,name=?,description=?,connector_type=?,
                    endpoint=?,dataset_id=?,auth_mode=?,sealed_secret=?,mapping_json=?,shared_dataset=1,model_use=1,
                    enabled=0,automatic=0,allowed_terms='',trial_passed=0,last_trial_at=NULL,
                    latency_ms=NULL,failure=NULL,consecutive_failures=0,retry_after_ms=?,updated_at=CURRENT_TIMESTAMP(6)
                WHERE id=? AND owner_user_id=? AND version=?
                """, config.name(), config.description(), config.type(), config.endpoint(), config.datasetId(),
                config.auth(), sealed, encode(config.mapping()),
                config.endpoint().equals(previous.config().endpoint()) ? previous.retryAfterMs() : 0L,
                previous.id(), previous.owner(), previous.version()));
    }

    void state(Row previous, String sealed, boolean enabled, List<String> terms) {
        changed(jdbc.update("""
                UPDATE ai_knowledge_connector SET version=version+1,sealed_secret=?,enabled=?,automatic=?,
                    allowed_terms=?,trial_passed=?,updated_at=CURRENT_TIMESTAMP(6)
                WHERE id=? AND owner_user_id=? AND version=?
                """, sealed, enabled, !terms.isEmpty(), String.join(",", terms), enabled && previous.trialPassed(),
                previous.id(), previous.owner(), previous.version()));
    }

    /** A newer probe supersedes older completions, even on the same configuration version. */
    void beginProbe(Row previous, boolean trial) {
        changed(jdbc.update("""
                UPDATE ai_knowledge_connector SET probe_sequence=probe_sequence+1,trial_passed=?
                WHERE id=? AND owner_user_id=? AND version=? AND probe_sequence=?
                """, !trial && previous.trialPassed(), previous.id(), previous.owner(), previous.version(), previous.probe()));
    }

    void finish(Row current, long latencyMs, String failure, int failures, long retryAfterMs,
                boolean trialPassed, LocalDateTime lastTrialAt) {
        changed(jdbc.update("""
                UPDATE ai_knowledge_connector SET latency_ms=?,failure=?,consecutive_failures=?,retry_after_ms=?,
                    trial_passed=?,last_trial_at=?
                WHERE id=? AND version=? AND probe_sequence=?
                """, latencyMs, failure, failures, retryAfterMs, trialPassed, lastTrialAt,
                current.id(), current.version(), current.probe()));
    }

    private static void changed(int count) {
        if (count != 1) throw BusinessException.coded(409, "EXTERNAL_VERSION_CONFLICT");
    }

    private Row row(ResultSet rs, int n) throws SQLException {
        Config config = new Config(rs.getString("name"), rs.getString("description"), rs.getString("connector_type"),
                rs.getString("endpoint"), rs.getString("dataset_id"), rs.getString("auth_mode"),
                decode(rs.getString("mapping_json")));
        return new Row(rs.getString("id"), rs.getLong("owner_user_id"), rs.getLong("version"), config,
                rs.getString("sealed_secret"), rs.getBoolean("shared_dataset") && rs.getBoolean("model_use"),
                rs.getBoolean("enabled"), rs.getBoolean("automatic"), terms(rs), rs.getLong("probe_sequence"),
                rs.getBoolean("trial_passed"), rs.getObject("last_trial_at", LocalDateTime.class),
                rs.getObject("latency_ms", Long.class), rs.getString("failure"),
                rs.getInt("consecutive_failures"), rs.getLong("retry_after_ms"));
    }

    private static List<String> terms(ResultSet rs) throws SQLException {
        String value = rs.getString("allowed_terms");
        return value.isEmpty() ? List.of() : List.of(value.split(","));
    }

    private String encode(Mapping mapping) {
        try {
            return mapping == null ? null : json.writeValueAsString(mapping);
        } catch (JsonProcessingException invalid) {
            throw BusinessException.coded(400, "EXTERNAL_INVALID_MAPPING");
        }
    }

    private Mapping decode(String mapping) {
        try {
            return mapping == null ? null : json.readValue(mapping, Mapping.class);
        } catch (JsonProcessingException invalid) {
            throw BusinessException.coded(500, "EXTERNAL_INVALID_MAPPING");
        }
    }
}
