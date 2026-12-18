package com.easyshell.server.ai.service;

import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.Set;
import java.util.regex.Pattern;

/** Display facts only. Neither recipients nor destinations come from this envelope. */
public record NoticeEvent(Code eventCode, Params eventParams) {
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY, DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private static final Pattern TASK = Pattern.compile("[A-Za-z0-9_-]{1,64}");
    private static final Set<String> COMPARATORS = Set.of("GT", "GTE", "LT", "LTE", "EQ", "NE");

    public enum Code {
        OPS_APPROVAL_PENDING, OPS_QUESTION_PENDING, OPS_START_FAILED, OPS_INVESTIGATION_INTERRUPTED,
        OPS_REPAIR_UNKNOWN, OPS_REPAIR_VERIFIED, OPS_REPAIR_NOT_VERIFIED, OPS_REPAIR_FAILED,
        MONITOR_FIRING, MONITOR_RECOVERED;

        private boolean matches(String kind) {
            return (this == MONITOR_FIRING || this == MONITOR_RECOVERED ? "MONITOR_ALERT" : "AI_OPS").equals(kind);
        }
    }

    public sealed interface Params permits Repair, Measurement {}
    public record Repair(String taskId) implements Params {}
    public record Measurement(String name, String metric, String comparator, double threshold, double current)
            implements Params {}

    public static NoticeEvent monitor(boolean recovered, String name, String metric, String comparator,
                                      double threshold, double current) {
        return new NoticeEvent(recovered ? Code.MONITOR_RECOVERED : Code.MONITOR_FIRING,
                new Measurement(name, metric, comparator, threshold, current));
    }

    private static boolean bounded(String text, int limit) {
        return text != null && !text.isBlank() && text.length() <= limit && text.chars().noneMatch(Character::isISOControl);
    }

    private NoticeEvent safe(SensitiveDataFilter filter) {
        if (eventParams == null) return this;
        return switch (eventCode) {
            case OPS_APPROVAL_PENDING, OPS_QUESTION_PENDING, OPS_START_FAILED, OPS_INVESTIGATION_INTERRUPTED -> null;
            case OPS_REPAIR_UNKNOWN, OPS_REPAIR_VERIFIED, OPS_REPAIR_NOT_VERIFIED, OPS_REPAIR_FAILED ->
                    eventParams instanceof Repair r && r.taskId() != null && TASK.matcher(r.taskId()).matches()
                            && r.taskId().equals(filter.filter(r.taskId())) ? this : null;
            case MONITOR_FIRING, MONITOR_RECOVERED -> {
                if (!(eventParams instanceof Measurement m) || !bounded(m.name(), 200) || !bounded(m.metric(), 128)
                        || m.comparator() == null || !COMPARATORS.contains(m.comparator())
                        || !Double.isFinite(m.threshold()) || !Double.isFinite(m.current())) yield null;
                String name = filter.filter(m.name());
                String metric = filter.filter(m.metric());
                yield bounded(name, 200) && bounded(metric, 128)
                        ? new NoticeEvent(eventCode, new Measurement(name, metric, m.comparator(), m.threshold(), m.current()))
                        : null;
            }
        };
    }

    public String encode(String kind, SensitiveDataFilter filter) {
        if (eventCode == null || !eventCode.matches(kind)) return null;
        NoticeEvent safe = safe(filter);
        // A bad display value must not suppress a real transition or prevent delivery.
        if (safe == null) safe = new NoticeEvent(eventCode, null);
        try {
            return JSON.writeValueAsString(safe);
        } catch (JsonProcessingException invalid) {
            return null;
        }
    }

    /** Reject unknown fields and scalar coercion; a damaged row must not break the rest of the page or batch. */
    public static NoticeEvent decode(String json, String kind, SensitiveDataFilter filter) {
        if (json == null || json.length() > 4096 || json.isBlank()) return null;
        try {
            var root = JSON.readTree(json);
            if (!root.isObject() || root.size() != 2 || !root.path("eventCode").isTextual()) return null;
            var code = Code.valueOf(root.get("eventCode").textValue());
            if (!code.matches(kind)) return null;
            var params = root.path("eventParams");
            Params data = null;
            if (!params.isNull()) {
                if (!params.isObject()) return null;
                if (params.size() == 1 && params.path("taskId").isTextual()) {
                    data = new Repair(params.get("taskId").textValue());
                } else if (params.size() == 5 && params.path("threshold").isNumber() && params.path("current").isNumber()) {
                    data = new Measurement(params.path("name").textValue(), params.path("metric").textValue(),
                            params.path("comparator").textValue(), params.get("threshold").doubleValue(),
                            params.get("current").doubleValue());
                } else return null;
            }
            return new NoticeEvent(code, data).safe(filter);
        } catch (JsonProcessingException | IllegalArgumentException invalid) {
            return null;
        }
    }
}
