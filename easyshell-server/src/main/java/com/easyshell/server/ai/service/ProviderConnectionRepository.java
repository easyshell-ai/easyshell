package com.easyshell.server.ai.service;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Repository;

import java.sql.PreparedStatement;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.function.Predicate;

/** JDBC repository for the Flyway-owned provider connection and model catalog. */
@Repository
public class ProviderConnectionRepository {
    // Older discovery writes may have stored a collation alias in m.connection_id.
    private static final String MODEL_ROWS = """
            SELECT m.*, c.id AS owner_id FROM ai_provider_model m
            JOIN ai_provider_connection c ON c.id=m.connection_id
            """;
    private final JdbcTemplate jdbc;

    public ProviderConnectionRepository(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    public record ConnectionRow(String id, String displayName, String preset, String protocol,
                                String authType, String baseUrl, String credentialCiphertext,
                                boolean enabled, Instant archivedAt, long revision,
                                String discoveryStatus, String discoveryError, Instant lastDiscoveryAt,
                                Long createdBy, Instant createdAt, Instant updatedAt) { }

    public record ModelRow(long id, String connectionId, String modelId, String displayName,
                           String source, boolean enabled, boolean missing, String capabilitiesJson,
                           Integer contextWindow, Integer maxOutputTokens, String paramsJson,
                           Instant firstSeenAt, Instant lastSeenAt) { }

    public List<ConnectionRow> listConnections(boolean includeArchived) {
        String sql = "SELECT * FROM ai_provider_connection"
                + (includeArchived ? "" : " WHERE archived_at IS NULL")
                + " ORDER BY created_at, id";
        return jdbc.query(sql, this::mapConnection);
    }

    public Optional<ConnectionRow> findConnection(String id) {
        return jdbc.query("SELECT * FROM ai_provider_connection WHERE id=?", this::mapConnection, id)
                .stream().findFirst();
    }

    public void insertConnection(String id, String displayName, String preset, String protocol,
                                 String authType, String baseUrl, String credentialCiphertext, Long createdBy) {
        jdbc.update("INSERT INTO ai_provider_connection(id,display_name,preset,protocol,auth_type,base_url,"
                        + "credential_ciphertext,enabled,revision,created_by) VALUES(?,?,?,?,?,?,?,TRUE,1,?)",
                id, displayName, preset, protocol, authType, baseUrl, credentialCiphertext, createdBy);
    }

    public int updateConnection(String id, long expectedRevision, String displayName, String baseUrl,
                                String credentialCiphertext, Boolean enabled, boolean clearCredential) {
        if (clearCredential) {
            return jdbc.update("UPDATE ai_provider_connection SET display_name=?,base_url=?,"
                            + "credential_ciphertext=NULL,enabled=COALESCE(?,enabled),revision=revision+1,"
                            + "updated_at=CURRENT_TIMESTAMP(6) WHERE id=? AND revision=?",
                    displayName, baseUrl, enabled, id, expectedRevision);
        }
        if (credentialCiphertext != null) {
            return jdbc.update("UPDATE ai_provider_connection SET display_name=?,base_url=?,"
                            + "credential_ciphertext=?,enabled=COALESCE(?,enabled),revision=revision+1,"
                            + "updated_at=CURRENT_TIMESTAMP(6) WHERE id=? AND revision=?",
                    displayName, baseUrl, credentialCiphertext, enabled, id, expectedRevision);
        }
        return jdbc.update("UPDATE ai_provider_connection SET display_name=?,base_url=?,"
                        + "enabled=COALESCE(?,enabled),revision=revision+1,updated_at=CURRENT_TIMESTAMP(6) "
                        + "WHERE id=? AND revision=?",
                displayName, baseUrl, enabled, id, expectedRevision);
    }

    public int archiveConnection(String id, long expectedRevision) {
        return jdbc.update("UPDATE ai_provider_connection SET enabled=FALSE,archived_at=CURRENT_TIMESTAMP(6),"
                + "revision=revision+1,updated_at=CURRENT_TIMESTAMP(6) WHERE id=? AND revision=?", id, expectedRevision);
    }

    public record Selection(String provider, String model) {}
    public record Binding(Selection requested, String connectionId, String modelId, boolean active) {}

    /** One indexed lookup per selection in one statement, using each catalog column's collation. */
    public List<Binding> bindings(List<Selection> selections) {
        if (selections.isEmpty()) return List.of();
        String lookup = """
                SELECT CAST(? AS DECIMAL(10,0)) AS slot_index, c.id, m.model_id, c.enabled, c.archived_at
                FROM ai_provider_connection c
                LEFT JOIN ai_provider_model m ON m.connection_id=c.id AND m.model_id=?
                WHERE c.id=?
                """;
        var args = new ArrayList<Object>();
        for (int i = 0; i < selections.size(); i++) {
            args.add(i);
            args.add(selections.get(i).model());
            args.add(selections.get(i).provider());
        }
        return jdbc.query(String.join(" UNION ALL ", Collections.nCopies(selections.size(), lookup)),
                (rs, row) -> new Binding(selections.get(rs.getInt(1)), rs.getString(2), rs.getString(3),
                        rs.getBoolean(4) && rs.getTimestamp(5) == null), args.toArray());
    }

    public boolean hasPlanReference(String connectionId, String modelId, Predicate<List<String>> matchesDefinitions) {
        if (Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM ai_scheduled_task t
                    JOIN ai_provider_connection c ON c.id=TRIM(t.ai_provider)
                    LEFT JOIN ai_provider_model m ON m.connection_id=c.id AND m.model_id=TRIM(t.ai_model)
                    WHERE UPPER(t.task_type)<>'SECURITY_SCAN' AND c.id=? AND (? IS NULL OR m.model_id=?))
                """, Boolean.class, connectionId, modelId, modelId))) return true;

        // Filter on the JSON field, not the ID: the document and the catalog may use different collations.
        return anyDefinitionMatches("""
                SELECT id,security_policy_json FROM ai_scheduled_task WHERE id>? AND UPPER(task_type)='SECURITY_SCAN'
                    AND (LOCATE(?,security_policy_json)>0 OR LOCATE(?,security_policy_json)>0)
                """, matchesDefinitions)
                || anyDefinitionMatches("""
                SELECT id,definition_json FROM ai_ops_plan WHERE id>? AND deleted=FALSE
                    AND (LOCATE(?,definition_json)>0 OR LOCATE(?,definition_json)>0)
                """, matchesDefinitions);
    }

    public boolean hasWorkflowReference(Predicate<List<String>> matchesDefinitions) {
        return anyDefinitionMatches("""
                SELECT id,definition_json FROM workflow_version WHERE id>?
                    AND (LOCATE(?,definition_json)>0 OR LOCATE(?,definition_json)>0)
                """, matchesDefinitions);
    }

    private boolean anyDefinitionMatches(String sql, Predicate<List<String>> matches) {
        record Definition(long id, String json) {}
        int batchSize = 64;
        long after = 0;
        while (true) {
            var batch = jdbc.query(sql + " ORDER BY id LIMIT ?",
                    (rs, row) -> new Definition(rs.getLong(1), rs.getString(2)), after, "\"provider\"", "\\u", batchSize);
            if (!batch.isEmpty() && matches.test(batch.stream().map(Definition::json).toList())) return true;
            if (batch.size() < batchSize) return false;
            after = batch.get(batch.size() - 1).id();
        }
    }

    public void setDiscovery(String id, String status, String error) {
        jdbc.update("UPDATE ai_provider_connection SET discovery_status=?,discovery_error=?,"
                        + "last_discovery_at=CURRENT_TIMESTAMP(6),updated_at=CURRENT_TIMESTAMP(6) WHERE id=?",
                status, trim(error, 200), id);
    }

    /** Lock only after discovery I/O, in the same order as a connection update. */
    public boolean lockDiscoveryTarget(String id, long revision) {
        return !jdbc.queryForList("""
                SELECT id FROM ai_provider_connection
                WHERE id=? AND revision=? AND enabled=TRUE AND archived_at IS NULL FOR UPDATE
                """, String.class, id, revision).isEmpty();
    }

    public void invalidateDiscovery(String id) {
        jdbc.update("""
                UPDATE ai_provider_model SET capabilities_json=NULL,
                    missing=CASE WHEN source='PROVIDER' THEN TRUE ELSE missing END
                WHERE connection_id=?
                """, id);
        jdbc.update("""
                UPDATE ai_provider_connection SET discovery_status='NEVER',discovery_error=NULL,last_discovery_at=NULL
                WHERE id=?
                """, id);
    }

    public List<ModelRow> listModels(String connectionId, boolean includeDisabled) {
        String sql = MODEL_ROWS + "WHERE c.id=?"
                + (includeDisabled ? "" : " AND m.enabled=TRUE AND m.missing=FALSE")
                + " ORDER BY m.model_id";
        return jdbc.query(sql, this::mapModel, connectionId);
    }

    public Optional<ModelRow> findModel(String connectionId, String modelId) {
        return jdbc.query(MODEL_ROWS + "WHERE c.id=? AND m.model_id=?",
                this::mapModel, connectionId, modelId).stream().findFirst();
    }

    public Optional<ModelRow> findModelById(long id) {
        return jdbc.query(MODEL_ROWS + "WHERE m.id=?", this::mapModel, id).stream().findFirst();
    }

    public long addModel(String connectionId, String modelId, String displayName, String source,
                         boolean enabled, String capabilitiesJson, Integer contextWindow,
                         Integer maxOutputTokens, String paramsJson) {
        KeyHolder key = new GeneratedKeyHolder();
        jdbc.update((org.springframework.jdbc.core.PreparedStatementCreator) connection -> {
            PreparedStatement ps = connection.prepareStatement(
                    "INSERT INTO ai_provider_model(connection_id,model_id,display_name,source,enabled,missing,"
                            + "capabilities_json,context_window,max_output_tokens,params_json) "
                            + "VALUES(?,?,?,?,?,FALSE,?,?,?,?)", Statement.RETURN_GENERATED_KEYS);
            ps.setString(1, connectionId);
            ps.setString(2, modelId);
            ps.setString(3, displayName);
            ps.setString(4, source);
            ps.setBoolean(5, enabled);
            ps.setString(6, capabilitiesJson);
            ps.setObject(7, contextWindow);
            ps.setObject(8, maxOutputTokens);
            ps.setString(9, paramsJson);
            return ps;
        }, key);
        Number id = key.getKeys().entrySet().stream()
                .filter(entry -> "id".equalsIgnoreCase(entry.getKey()))
                .map(java.util.Map.Entry::getValue).filter(Number.class::isInstance)
                .map(Number.class::cast).findFirst().orElse(null);
        if (id == null) {
            id = key.getKeys().values().stream().filter(Number.class::isInstance)
                    .map(Number.class::cast).findFirst().orElse(null);
        }
        if (id == null) throw new IllegalStateException("Provider model insert did not return an id");
        return id.longValue();
    }

    /** Replace the discovery snapshot. Dedicated limit columns belong to the operator. */
    public void upsertDiscoveredModel(String connectionId, String modelId, String displayName, String capabilitiesJson) {
        int updated = jdbc.update("UPDATE ai_provider_model SET connection_id=?,display_name=COALESCE(display_name,?),"
                        + "missing=FALSE,last_seen_at=CURRENT_TIMESTAMP(6),"
                        + "capabilities_json=? "
                        + "WHERE connection_id=? AND model_id=?",
                connectionId, displayName, capabilitiesJson, connectionId, modelId);
        if (updated == 0) {
            // A newly discovered model is usable by default. Existing rows keep their
            // operator-selected enabled state; discovery never re-enables a disabled model.
            addModel(connectionId, modelId, displayName, "PROVIDER", true,
                    capabilitiesJson, null, null, null);
        }
    }

    public void markMissingExcept(String connectionId, List<String> seenModelIds) {
        if (seenModelIds.isEmpty()) {
            jdbc.update("UPDATE ai_provider_model SET missing=TRUE,last_seen_at=CURRENT_TIMESTAMP(6) "
                    + "WHERE connection_id=? AND source='PROVIDER'", connectionId);
            return;
        }
        String placeholders = String.join(",", java.util.Collections.nCopies(seenModelIds.size(), "?"));
        Object[] args = new Object[seenModelIds.size() + 1];
        args[0] = connectionId;
        for (int i = 0; i < seenModelIds.size(); i++) args[i + 1] = seenModelIds.get(i);
        jdbc.update("UPDATE ai_provider_model SET missing=TRUE,last_seen_at=CURRENT_TIMESTAMP(6) "
                + "WHERE connection_id=? AND source='PROVIDER' AND model_id NOT IN (" + placeholders + ")", args);
    }

    public int updateModel(long id, Boolean enabled, String displayName, Integer contextWindow,
                           Integer maxOutputTokens, String paramsJson) {
        return jdbc.update("UPDATE ai_provider_model SET enabled=COALESCE(?,enabled),"
                        + "display_name=COALESCE(?,display_name),context_window=COALESCE(?,context_window),"
                        + "max_output_tokens=COALESCE(?,max_output_tokens),params_json=COALESCE(?,params_json) "
                        + "WHERE id=?",
                enabled, displayName, contextWindow, maxOutputTokens, paramsJson, id);
    }

    public int deleteModel(long id) {
        return jdbc.update("DELETE FROM ai_provider_model WHERE id=?", id);
    }

    public List<ModelRow> modelsForConnections(List<String> connectionIds) {
        if (connectionIds.isEmpty()) return List.of();
        String placeholders = String.join(",", java.util.Collections.nCopies(connectionIds.size(), "?"));
        return jdbc.query(MODEL_ROWS + "WHERE m.enabled=TRUE AND m.missing=FALSE "
                + "AND c.id IN (" + placeholders + ") ORDER BY c.id,m.model_id",
                this::mapModel, connectionIds.toArray());
    }

    private ConnectionRow mapConnection(java.sql.ResultSet rs, int rowNum) throws java.sql.SQLException {
        return new ConnectionRow(rs.getString("id"), rs.getString("display_name"), rs.getString("preset"),
                rs.getString("protocol"), rs.getString("auth_type"), rs.getString("base_url"),
                rs.getString("credential_ciphertext"), rs.getBoolean("enabled"),
                instant(rs.getTimestamp("archived_at")), rs.getLong("revision"),
                rs.getString("discovery_status"), rs.getString("discovery_error"),
                instant(rs.getTimestamp("last_discovery_at")),
                rs.getObject("created_by", Long.class), instant(rs.getTimestamp("created_at")),
                instant(rs.getTimestamp("updated_at")));
    }

    private ModelRow mapModel(java.sql.ResultSet rs, int rowNum) throws java.sql.SQLException {
        return new ModelRow(rs.getLong("id"), rs.getString("owner_id"), rs.getString("model_id"),
                rs.getString("display_name"), rs.getString("source"), rs.getBoolean("enabled"),
                rs.getBoolean("missing"), rs.getString("capabilities_json"),
                rs.getObject("context_window", Integer.class), rs.getObject("max_output_tokens", Integer.class),
                rs.getString("params_json"), instant(rs.getTimestamp("first_seen_at")),
                instant(rs.getTimestamp("last_seen_at")));
    }

    private Instant instant(Timestamp value) { return value == null ? null : value.toInstant(); }

    private String trim(String value, int max) {
        if (value == null) return null;
        return value.length() <= max ? value : value.substring(0, max);
    }
}
