package com.easyshell.server.ai.action;

import com.easyshell.server.ai.action.BusinessDraft.DraftFields;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.ai.service.ChatModelAvailability;
import com.easyshell.server.common.exception.BusinessException;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.cfg.CoercionAction;
import com.fasterxml.jackson.databind.cfg.CoercionInputShape;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.type.LogicalType;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import static com.easyshell.server.ai.action.BusinessDrafts.*;

@Component
@RequiredArgsConstructor
class DraftInputs {
    private static final Set<String> SUGGESTIONS = Set.of("name", "objective", "scope", "model", "host", "targetSelector");
    private static final Pattern USER_INFO = Pattern.compile("://[^/\\s?#]*@");
    // The application mapper allows unknown properties and scalar conversions. A saved edit must
    // be an exact form snapshot, even when a client posts a nested approval or a duplicate key.
    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS, DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES,
                    DeserializationFeature.FAIL_ON_NUMBERS_FOR_ENUMS)
            .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
            .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
            .withCoercionConfig(LogicalType.Textual, c -> c
                    .setCoercion(CoercionInputShape.Integer, CoercionAction.Fail)
                    .setCoercion(CoercionInputShape.Float, CoercionAction.Fail)
                    .setCoercion(CoercionInputShape.Boolean, CoercionAction.Fail))
            .build();
    private final SensitiveDataFilter sensitive;
    private final JdbcTemplate jdbc;

    static <T> T decode(String value, Class<T> type) {
        try {
            T result = JSON.readValue(value, type);
            if (result != null) return result;
        } catch (JsonProcessingException malformed) {
            // Parser diagnostics can contain private fields.
        }
        throw invalid();
    }

    static String encode(Object value) {
        try {
            return JSON.writeValueAsString(value);
        } catch (JsonProcessingException malformed) {
            throw invalid();
        }
    }

    BusinessDraft.Edit edit(String type, String body) {
        if (body == null) throw invalid();
        var edit = decode(body, BusinessDraft.Edit.class);
        if (edit.version() < 1 || edit.fields() == null) throw invalid();
        validate(type, edit.fields());
        return edit;
    }

    static boolean validSuggestions(String type, Map<String, String> hints) {
        return SUGGESTIONS.containsAll(hints.keySet()) && (!hints.containsKey("targetSelector")
                || PLAN.equals(type) && Set.of("ONLINE", "NETWORK").contains(hints.get("targetSelector")) && !hints.containsKey("host"));
    }

    DraftFields suggest(String type, Map<String, String> hints, List<String> hosts) {
        if (MANUAL.equals(type)) return empty();
        String model = hints.get("model");
        if (model != null && (model.isBlank() || model.length() > 256 || !model.equals(model.strip()))) model = null;
        String provider = null;
        if (model != null) {
            // A bare, unresolved name stays unpaired so the original selector can request a
            // replacement. Never substitute the conversation's model or pick the first provider.
            var matches = jdbc.query("""
                    SELECT c.id,m.model_id FROM ai_provider_model m
                    JOIN ai_provider_connection c ON c.id=m.connection_id
                    WHERE c.enabled=TRUE AND c.archived_at IS NULL AND m.enabled=TRUE AND m.missing=FALSE
                      AND (m.model_id=? OR m.display_name=?)
                      AND (CAST(m.model_id AS BINARY(1024))=CAST(? AS BINARY(1024))
                        OR CAST(m.display_name AS BINARY(1024))=CAST(? AS BINARY(1024))) LIMIT 2
                    """, (rs, row) -> Map.entry(rs.getString(1), rs.getString(2)), model, model, model, model);
            if (matches.size() == 1 && ChatModelAvailability.available(jdbc, matches.get(0).getKey(),
                    matches.get(0).getValue(), false)) {
                provider = matches.get(0).getKey();
                model = matches.get(0).getValue();
            }
        }
        var fields = new DraftFields(PLAN.equals(type) ? hints.get("name") : null, hints.get("objective"),
                SCAN.equals(type) ? hints.get("scope") : null, model, provider, null, null,
                hosts.isEmpty() ? null : "agent", hosts, null, null, null,
                "NETWORK".equals(hints.get("targetSelector")) ? List.of() : null, null);
        validate(type, fields);
        return fields;
    }

    static DraftFields empty() {
        return new DraftFields(null, null, null, null, null, null, null, null, null, null, null, null, null, null);
    }

    private void validate(String type, DraftFields f) {
        if (SCAN.equals(type) && (f.name() != null || f.enabled() != null || f.notifyCompleted() != null
                || f.notifyChannels() != null || f.networkTargets() != null || f.probeIds() != null
                || "cluster".equals(f.targetType()))) throw invalid();
        if (PLAN.equals(type) && (f.scope() != null || f.agentKey() != null)) throw invalid();
        if (f.targetType() != null && !Set.of("agent", "cluster").contains(f.targetType())) throw invalid();
        text(f.name(), 128);
        text(f.objective(), SCAN.equals(type) ? 2000 : 4000);
        text(f.scope(), 2000);
        text(f.model(), 256);
        text(f.provider(), 128);
        text(f.agentKey(), 64);
        if (f.reasoningEffort() != null && !Set.of("", "low", "medium", "high").contains(f.reasoningEffort())) {
            throw invalid();
        }
        strings(f.targetIds(), 50, 64);
        strings(f.notifyChannels(), 20, 128);
        strings(f.networkTargets(), 50, 512);
        if (f.probeIds() != null && (f.probeIds().size() > 50 || f.probeIds().stream().anyMatch(id -> id == null || id <= 0)
                || new HashSet<>(f.probeIds()).size() != f.probeIds().size())) throw invalid();
    }

    private void strings(List<String> values, int limit, int length) {
        if (values == null) return;
        if (values.size() > limit || new HashSet<>(values).size() != values.size()) throw invalid();
        for (String value : values) {
            if (value == null || value.isBlank() || !value.equals(value.strip())) throw invalid();
            text(value, length);
        }
    }

    private void text(String value, int max) {
        if (value == null) return;
        if (value.length() > max || value.indexOf('\0') >= 0 || USER_INFO.matcher(value).find()
                || !value.equals(sensitive.filter(value))) throw invalid();
    }

    static BusinessException invalid() {
        return new BusinessException(400, "CHAT_DRAFT_INVALID");
    }
}
