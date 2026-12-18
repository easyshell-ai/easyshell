package com.easyshell.server.service;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.dto.ClusterCustomFieldRequest;
import com.easyshell.server.model.vo.ClusterCustomFieldVO;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.PreparedStatement;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Cluster custom field definitions and membership values.
 *
 * <p>Definitions belong to a cluster. Values belong to a cluster membership, so a host can
 * have different values in different clusters. Batch additions deliberately apply one value
 * set to every host added by that request.</p>
 */
@Service
public class ClusterCustomFieldService {

    public static final String TYPE_TEXT = "text";
    public static final String TYPE_SINGLE = "single_select";
    public static final String TYPE_MULTI = "multi_select";
    private static final Set<String> TYPES = Set.of(TYPE_TEXT, TYPE_SINGLE, TYPE_MULTI);
    private static final int MAX_FIELDS = 30;
    private static final int MAX_OPTIONS = 50;
    private static final int MAX_OPTION_LENGTH = 128;
    private static final int MAX_TEXT_LENGTH = 2000;
    private static final int HOST_BATCH_SIZE = 500;

    private final JdbcTemplate jdbc;
    private final ObjectMapper json;

    public ClusterCustomFieldService(JdbcTemplate jdbc, ObjectMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    @Transactional(readOnly = true)
    public List<ClusterCustomFieldVO> listFields(long clusterId) {
        return loadFields(clusterId).stream().map(this::toVO).toList();
    }

    @Transactional(readOnly = true)
    public Map<Long, List<ClusterCustomFieldVO>> listAllFields() {
        var fields = new LinkedHashMap<Long, List<ClusterCustomFieldVO>>();
        jdbc.query("""
                SELECT id,label,field_type,options_json,required,sort_order,cluster_id
                FROM cluster_custom_field ORDER BY cluster_id,sort_order,id
                """, rs -> {
            fields.computeIfAbsent(rs.getLong(7), ignored -> new ArrayList<>()).add(toVO(fieldRow(rs)));
        });
        return fields;
    }

    /**
     * Reconciles definitions. A null list preserves current fields (old clients); an empty
     * list removes all of them. Removed fields also lose their stored values.
     */
    @Transactional
    public void reconcile(long clusterId, List<ClusterCustomFieldRequest> requests) {
        if (requests == null) return;
        if (requests.size() > MAX_FIELDS) throw new BusinessException(400, "Too many cluster custom fields");
        Map<Long, FieldRow> existing = new LinkedHashMap<>();
        for (FieldRow row : loadFields(clusterId)) existing.put(row.id(), row);
        Set<Long> seen = new LinkedHashSet<>();
        Set<String> labels = new LinkedHashSet<>();
        int order = 0;
        for (ClusterCustomFieldRequest request : requests) {
            if (request == null) throw new BusinessException(400, "Invalid cluster custom field");
            String label = label(request.getLabel());
            if (!labels.add(label.toLowerCase(Locale.ROOT))) {
                throw new BusinessException(400, "Duplicate cluster custom field label: " + label);
            }
            String type = type(request.getType());
            List<String> options = options(type, request.getOptions());
            boolean required = Boolean.TRUE.equals(request.getRequired());
            int sortOrder = request.getSortOrder() == null ? order : request.getSortOrder();
            order++;
            Long id = request.getId();
            if (id == null) {
                long generated = insertField(clusterId, label, type, options, required, sortOrder);
                seen.add(generated);
                continue;
            }
            FieldRow current = existing.get(id);
            if (current == null) throw new BusinessException(400, "Unknown cluster custom field: " + id);
            if (!seen.add(id)) throw new BusinessException(400, "Duplicate cluster custom field id: " + id);
            updateField(id, label, type, options, required, sortOrder);
            if (!current.type().equals(type) || !current.options().equals(options)) {
                // A changed domain makes old values untrustworthy; clear them rather than
                // exposing a value that no longer satisfies the field definition.
                jdbc.update("DELETE FROM cluster_agent_field WHERE field_id=?", id);
            }
        }
        for (Long removed : existing.keySet()) {
            if (seen.contains(removed)) continue;
            jdbc.update("DELETE FROM cluster_agent_field WHERE field_id=?", removed);
            jdbc.update("DELETE FROM cluster_custom_field WHERE id=? AND cluster_id=?", removed, clusterId);
        }
    }

    /**
     * Validates and normalizes values for newly added members. Missing optional fields are
     * omitted; a required field with no value rejects the whole batch before membership changes.
     */
    @Transactional(readOnly = true, noRollbackFor = BusinessException.class)
    public Map<Long, Object> validateValues(long clusterId, Map<String, Object> raw) {
        return validateValues(clusterId, raw, true);
    }

    /** Existing members may update only selected fields; required fields not supplied keep their value. */
    @Transactional(readOnly = true)
    public Map<Long, Object> validateUpdateValues(long clusterId, Map<String, Object> raw) {
        return validateValues(clusterId, raw, false);
    }

    /** Validates definitions and defaults before a new cluster has persisted field IDs. */
    public void validateDraftFields(Map<String, ClusterCustomFieldRequest> definitions, Map<String, Object> raw) {
        if (definitions.size() > MAX_FIELDS) throw new BusinessException(400, "Too many cluster custom fields");
        if (!definitions.keySet().containsAll(raw.keySet())) {
            throw new BusinessException(400, "Unknown cluster custom field");
        }
        Set<String> labels = new LinkedHashSet<>();
        for (var entry : definitions.entrySet()) {
            ClusterCustomFieldRequest request = entry.getValue();
            String label = label(request.getLabel());
            if (!labels.add(label.toLowerCase(Locale.ROOT))) {
                throw new BusinessException(400, "Duplicate cluster custom field label: " + label);
            }
            String type = type(request.getType());
            FieldRow field = new FieldRow(0, label, type, options(type, request.getOptions()),
                    Boolean.TRUE.equals(request.getRequired()), 0);
            normalizedValue(field, raw.get(entry.getKey()), true);
        }
    }

    private Map<Long, Object> validateValues(long clusterId, Map<String, Object> raw, boolean requireMissing) {
        List<FieldRow> fields = loadFields(clusterId);
        Map<Long, FieldRow> byId = new LinkedHashMap<>();
        for (FieldRow field : fields) byId.put(field.id(), field);
        Map<String, Object> supplied = raw == null ? Map.of() : raw;
        for (String key : supplied.keySet()) {
            Long id;
            try {
                id = Long.valueOf(key);
            } catch (RuntimeException invalid) {
                throw new BusinessException(400, "Unknown cluster custom field: " + key);
            }
            if (!byId.containsKey(id)) throw new BusinessException(400, "Unknown cluster custom field: " + key);
        }
        Map<Long, Object> normalized = new LinkedHashMap<>();
        for (FieldRow field : fields) {
            Object value = normalizedValue(field, supplied.get(String.valueOf(field.id())), requireMissing);
            if (value != null) normalized.put(field.id(), value);
        }
        return normalized;
    }

    private static Object normalizedValue(FieldRow field, Object value, boolean requireMissing) {
        boolean empty = value == null
                || value instanceof String text && text.isBlank()
                || value instanceof Collection<?> collection && collection.isEmpty();
        if (empty) {
            if (requireMissing && field.required()) throw new BusinessException(400,
                    "Cluster custom field is required: " + field.label());
            return null;
        }
        return switch (field.type()) {
            case TYPE_TEXT -> textValue(field, value);
            case TYPE_SINGLE -> singleValue(field, value);
            case TYPE_MULTI -> multiValue(field, value);
            default -> throw new BusinessException(400, "Unsupported cluster custom field type");
        };
    }

    @Transactional
    public void saveValues(long clusterId, Collection<String> agentIds, Map<Long, Object> values) {
        if (agentIds == null || agentIds.isEmpty() || values == null || values.isEmpty()) return;
        Timestamp now = Timestamp.valueOf(LocalDateTime.now());
        for (String agentId : new LinkedHashSet<>(agentIds)) {
            if (agentId == null || agentId.isBlank()) continue;
            for (Map.Entry<Long, Object> entry : values.entrySet()) {
                String serialized;
                try {
                    serialized = json.writeValueAsString(entry.getValue());
                } catch (Exception invalid) {
                    throw new BusinessException(400, "Cluster custom field value cannot be serialized");
                }
                int updated = jdbc.update("UPDATE cluster_agent_field SET value_json=?, updated_at=? "
                                + "WHERE cluster_id=? AND agent_id=? AND field_id=?",
                        serialized, now, clusterId, agentId, entry.getKey());
                if (updated == 0) {
                    jdbc.update("INSERT INTO cluster_agent_field(cluster_id,agent_id,field_id,value_json,updated_at) "
                                    + "VALUES(?,?,?,?,?)",
                            clusterId, agentId, entry.getKey(), serialized, now);
                }
            }
        }
    }

    @Transactional
    public void deleteCluster(long clusterId) {
        jdbc.update("DELETE FROM cluster_agent_field WHERE cluster_id=?", clusterId);
        jdbc.update("DELETE FROM cluster_custom_field WHERE cluster_id=?", clusterId);
    }

    @Transactional
    public void deleteMember(long clusterId, String agentId) {
        if (agentId == null || agentId.isBlank()) return;
        jdbc.update("DELETE FROM cluster_agent_field WHERE cluster_id=? AND agent_id=?", clusterId, agentId);
    }

    @Transactional(readOnly = true)
    public Map<String, Map<String, Object>> valuesByAgent(long clusterId) {
        Set<Long> currentFields = new LinkedHashSet<>();
        for (FieldRow field : loadFields(clusterId)) currentFields.add(field.id());
        Map<String, Map<String, Object>> result = new LinkedHashMap<>();
        try {
            jdbc.query("SELECT agent_id,field_id,value_json FROM cluster_agent_field WHERE cluster_id=? "
                            + "ORDER BY agent_id,field_id",
                    rs -> {
                        String agentId = rs.getString(1);
                        long fieldId = rs.getLong(2);
                        if (!currentFields.contains(fieldId)) return;
                        Object value = parseValue(rs.getString(3));
                        result.computeIfAbsent(agentId, ignored -> new LinkedHashMap<>())
                                .put(String.valueOf(fieldId), value);
                    }, clusterId);
        } catch (DataAccessException unavailable) {
            return Map.of();
        }
        return result;
    }

    /** All cluster field definitions and this host's values across its memberships. */
    @Transactional(readOnly = true)
    public List<HostCustomFieldValue> forAgent(String agentId) {
        if (agentId == null || agentId.isBlank()) return List.of();
        try {
            return forAgents(List.of(agentId)).getOrDefault(agentId, List.of());
        } catch (DataAccessException unavailable) {
            return List.of();
        }
    }

    /** Hosts with field definitions, in request order. A failed query aborts the entire read. */
    @Transactional(readOnly = true)
    public Map<String, List<HostCustomFieldValue>> forAgents(Collection<String> agentIds) {
        if (agentIds == null || agentIds.isEmpty()) return Map.of();
        List<String> ids = agentIds.stream().filter(id -> id != null && !id.isBlank()).distinct().toList();
        var result = new LinkedHashMap<String, List<HostCustomFieldValue>>();
        for (int start = 0; start < ids.size(); start += HOST_BATCH_SIZE) {
            List<String> batch = ids.subList(start, Math.min(start + HOST_BATCH_SIZE, ids.size()));
            var fields = new LinkedHashMap<String, List<HostCustomFieldValue>>();
            for (String id : batch) fields.put(id, new ArrayList<>());
            String placeholders = String.join(",", Collections.nCopies(batch.size(), "?"));
            jdbc.query("""
                    SELECT ca.agent_id,c.id,c.name,f.id,f.label,f.field_type,v.agent_id,v.value_json
                    FROM cluster_agent ca
                    JOIN cluster c ON c.id=ca.cluster_id
                    JOIN cluster_custom_field f ON f.cluster_id=c.id
                    LEFT JOIN cluster_agent_field v ON v.cluster_id=c.id
                        AND v.agent_id=ca.agent_id AND v.field_id=f.id
                    WHERE ca.agent_id IN (%s) ORDER BY c.name,c.id,f.sort_order,f.id
                    """.formatted(placeholders), rs -> {
                // Collation can admit aliases in both the batch predicate and the value join.
                String memberId = rs.getString(1);
                var values = fields.get(memberId);
                if (values == null) return;
                Object value = memberId.equals(rs.getString(7)) ? parseValue(rs.getString(8)) : null;
                values.add(new HostCustomFieldValue(rs.getLong(2), rs.getString(3), rs.getLong(4),
                        rs.getString(5), rs.getString(6), value));
            }, batch.toArray());
            fields.values().removeIf(List::isEmpty);
            result.putAll(fields);
        }
        return result;
    }

    private List<FieldRow> loadFields(long clusterId) {
        return jdbc.query("SELECT id,label,field_type,options_json,required,sort_order "
                        + "FROM cluster_custom_field WHERE cluster_id=? ORDER BY sort_order,id",
                (rs, row) -> fieldRow(rs), clusterId);
    }

    private FieldRow fieldRow(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new FieldRow(rs.getLong(1), rs.getString(2), rs.getString(3),
                parseOptions(rs.getString(4)), rs.getBoolean(5), rs.getInt(6));
    }

    private long insertField(long clusterId, String label, String type, List<String> options,
                             boolean required, int sortOrder) {
        KeyHolder keys = new GeneratedKeyHolder();
        jdbc.update((java.sql.Connection connection) -> {
            PreparedStatement statement = connection.prepareStatement(
                    "INSERT INTO cluster_custom_field(cluster_id,label,field_type,options_json,required,"
                            + "sort_order,created_at) VALUES(?,?,?,?,?,?,?)",
                    java.sql.Statement.RETURN_GENERATED_KEYS);
            statement.setLong(1, clusterId);
            statement.setString(2, label);
            statement.setString(3, type);
            statement.setString(4, optionsJson(options));
            statement.setBoolean(5, required);
            statement.setInt(6, sortOrder);
            statement.setTimestamp(7, Timestamp.valueOf(LocalDateTime.now()));
            return statement;
        }, keys);
        Number key = keys.getKey();
        if (key == null || key.longValue() <= 0) throw new BusinessException(500, "Cluster custom field not created");
        return key.longValue();
    }

    private void updateField(long id, String label, String type, List<String> options,
                             boolean required, int sortOrder) {
        jdbc.update("UPDATE cluster_custom_field SET label=?,field_type=?,options_json=?,required=?,sort_order=? "
                + "WHERE id=?", label, type, optionsJson(options), required, sortOrder, id);
    }

    private ClusterCustomFieldVO toVO(FieldRow row) {
        return ClusterCustomFieldVO.builder().id(row.id()).label(row.label()).type(row.type())
                .options(row.options()).required(row.required()).sortOrder(row.sortOrder()).build();
    }

    private static String label(String value) {
        if (value == null || value.isBlank()) throw new BusinessException(400, "Cluster custom field label is required");
        String trimmed = value.trim();
        if (trimmed.length() > 64) throw new BusinessException(400, "Cluster custom field label is too long");
        return trimmed;
    }

    private static String type(String value) {
        String normalized = value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
        if (!TYPES.contains(normalized)) throw new BusinessException(400, "Invalid cluster custom field type");
        return normalized;
    }

    private static List<String> options(String type, List<String> values) {
        if (TYPE_TEXT.equals(type)) return List.of();
        LinkedHashSet<String> normalized = new LinkedHashSet<>();
        if (values != null) {
            for (String value : values) {
                if (value == null || value.isBlank()) continue;
                String trimmed = value.trim();
                if (trimmed.length() > MAX_OPTION_LENGTH) {
                    throw new BusinessException(400, "Cluster custom field option is too long");
                }
                normalized.add(trimmed);
            }
        }
        if (normalized.isEmpty()) throw new BusinessException(400, "Select fields require at least one option");
        if (normalized.size() > MAX_OPTIONS) throw new BusinessException(400, "Too many cluster custom field options");
        return List.copyOf(normalized);
    }

    private static String textValue(FieldRow field, Object value) {
        if (value instanceof Collection<?> || value instanceof Map<?, ?>) {
            throw new BusinessException(400, "Cluster custom field must be text: " + field.label());
        }
        String text = String.valueOf(value).trim();
        if (text.length() > MAX_TEXT_LENGTH) {
            throw new BusinessException(400, "Cluster custom field value is too long: " + field.label());
        }
        return text;
    }

    private static String singleValue(FieldRow field, Object value) {
        if (value instanceof Collection<?> || value instanceof Map<?, ?>) {
            throw new BusinessException(400, "Cluster custom field must be one option: " + field.label());
        }
        String text = String.valueOf(value).trim();
        if (!field.options().contains(text)) {
            throw new BusinessException(400, "Invalid cluster custom field option: " + field.label());
        }
        return text;
    }

    private static List<String> multiValue(FieldRow field, Object value) {
        Collection<?> supplied;
        if (value instanceof Collection<?> collection) {
            supplied = collection;
        } else if (value instanceof String text) {
            supplied = List.of(text);
        } else {
            throw new BusinessException(400, "Cluster custom field must be a list: " + field.label());
        }
        LinkedHashSet<String> selected = new LinkedHashSet<>();
        for (Object item : supplied) {
            if (item == null) continue;
            String text = String.valueOf(item).trim();
            if (text.isEmpty()) continue;
            if (!field.options().contains(text)) {
                throw new BusinessException(400, "Invalid cluster custom field option: " + field.label());
            }
            selected.add(text);
        }
        if (selected.isEmpty() && field.required()) {
            throw new BusinessException(400, "Cluster custom field is required: " + field.label());
        }
        return List.copyOf(selected);
    }

    private List<String> parseOptions(String raw) {
        if (raw == null || raw.isBlank()) return List.of();
        try {
            List<String> values = json.readValue(raw, new TypeReference<List<String>>() { });
            return values == null ? List.of() : List.copyOf(values);
        } catch (Exception invalid) {
            return List.of();
        }
    }

    private Object parseValue(String raw) {
        if (raw == null || raw.isBlank()) return null;
        try {
            return json.readValue(raw, Object.class);
        } catch (Exception invalid) {
            return null;
        }
    }

    private String optionsJson(List<String> options) {
        if (options == null || options.isEmpty()) return null;
        try {
            return json.writeValueAsString(options);
        } catch (Exception invalid) {
            throw new BusinessException(400, "Cluster custom field options cannot be serialized");
        }
    }

    private record FieldRow(long id, String label, String type, List<String> options,
                            boolean required, int sortOrder) { }

    public record HostCustomFieldValue(long clusterId, String clusterName, long fieldId,
                                       String label, String type, Object value) { }
}
