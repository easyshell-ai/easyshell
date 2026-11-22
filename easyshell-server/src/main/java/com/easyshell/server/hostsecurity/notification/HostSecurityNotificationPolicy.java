package com.easyshell.server.hostsecurity.notification;

import com.easyshell.server.hostsecurity.model.HostSecuritySeverity;
import com.fasterxml.jackson.databind.JsonNode;

import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;

/**
 * Typed notification policy from {@code ai_scheduled_task.security_policy_json.notifications}
 * (or {@code notifyPolicy}): {@code {"minSeverity":"HIGH|MEDIUM|LOW","channels":[...],"events":[...]}}.
 * {@code minimumSeverity} is accepted as the UI/legacy alias. Severity is a threshold, never a
 * model-supplied free text. Missing event list means all five routable events; an empty channel
 * list means no notification at all.
 */
public record HostSecurityNotificationPolicy(HostSecuritySeverity minSeverity,
                                             Set<String> channels,
                                             Set<String> events) {

    private static final int MAX_CHANNELS = 8;

    public static HostSecurityNotificationPolicy none() {
        return new HostSecurityNotificationPolicy(HostSecuritySeverity.HIGH, Set.of(),
                HostSecurityNotificationEvent.POLICY_EVENTS);
    }

    /** Manual scans have no plan row; in-app is internal and safe, external delivery is opt-in. */
    public static HostSecurityNotificationPolicy inAppOnly() {
        return new HostSecurityNotificationPolicy(HostSecuritySeverity.HIGH, Set.of("inapp"),
                HostSecurityNotificationEvent.POLICY_EVENTS);
    }

    public boolean allows(HostSecuritySeverity severity, String eventType) {
        if (severity == null || eventType == null || !events.contains(eventType)) return false;
        return rank(severity) >= rank(minSeverity);
    }

    public static HostSecurityNotificationPolicy parse(JsonNode node) {
        if (node == null || node.isNull()) return none();
        if (!node.isObject()) return none();

        // H-3A examples used {"HIGH":["inapp"]}; keep that shape usable while the typed form
        // {"minSeverity":...,"channels":[...],"events":[...]} is the canonical contract.
        if (!node.has("minSeverity") && !node.has("minimumSeverity")
                && !node.has("channels") && !node.has("events")) {
            return parseSeverityMap(node);
        }

        JsonNode severityNode = node.has("minSeverity")
                ? node.get("minSeverity") : node.get("minimumSeverity");
        HostSecuritySeverity min = parseSeverity(severityNode, HostSecuritySeverity.HIGH);
        Set<String> channels = parseChannels(node.get("channels"));
        Set<String> events = parseEvents(node.get("events"));
        return new HostSecurityNotificationPolicy(min, channels, events);
    }

    private static HostSecurityNotificationPolicy parseSeverityMap(JsonNode node) {
        HostSecuritySeverity min = null;
        Set<String> channels = new LinkedHashSet<>();
        var fields = node.fields();
        while (fields.hasNext()) {
            var field = fields.next();
            HostSecuritySeverity severity = parseSeverity(field.getKey());
            if (severity == null) continue;
            if (min == null || rank(severity) < rank(min)) min = severity;
            JsonNode values = field.getValue();
            if (values != null && values.isArray()) {
                for (JsonNode value : values) addChannel(channels, value);
            }
        }
        if (min == null) min = HostSecuritySeverity.HIGH;
        return new HostSecurityNotificationPolicy(min, Set.copyOf(channels),
                HostSecurityNotificationEvent.POLICY_EVENTS);
    }

    private static Set<String> parseChannels(JsonNode node) {
        Set<String> channels = new LinkedHashSet<>();
        if (node != null && node.isArray()) {
            for (JsonNode value : node) {
                if (channels.size() >= MAX_CHANNELS) break;
                addChannel(channels, value);
            }
        }
        return Set.copyOf(channels);
    }

    private static void addChannel(Set<String> channels, JsonNode value) {
        if (value == null || !value.isTextual()) return;
        String channel = value.asText().trim().toLowerCase(Locale.ROOT);
        if (channel.matches("[a-z0-9][a-z0-9._-]{0,31}")) channels.add(channel);
    }

    private static Set<String> parseEvents(JsonNode node) {
        Set<String> events = new LinkedHashSet<>();
        if (node == null || node.isNull()) return HostSecurityNotificationEvent.POLICY_EVENTS;
        if (node.isArray()) {
            for (JsonNode value : node) {
                if (value == null || !value.isTextual()) continue;
                String event = value.asText().trim().toUpperCase(Locale.ROOT);
                // The security UI historically offered "REOPENED"; the wire event is
                // FINDING_REOPENED. Accept both so an existing saved policy keeps working.
                if ("REOPENED".equals(event)) event = HostSecurityNotificationEvent.FINDING_REOPENED;
                if (HostSecurityNotificationEvent.POLICY_EVENTS.contains(event)) events.add(event);
            }
        }
        return Set.copyOf(events);
    }

    private static HostSecuritySeverity parseSeverity(JsonNode node, HostSecuritySeverity fallback) {
        if (node == null || !node.isTextual()) return fallback;
        HostSecuritySeverity parsed = parseSeverity(node.asText());
        return parsed == null ? fallback : parsed;
    }

    private static HostSecuritySeverity parseSeverity(String value) {
        if (value == null) return null;
        try {
            return HostSecuritySeverity.valueOf(value.trim().toUpperCase(Locale.ROOT));
        } catch (RuntimeException invalid) {
            return null;
        }
    }

    private static int rank(HostSecuritySeverity severity) {
        return switch (severity) {
            case HIGH -> 3;
            case MEDIUM -> 2;
            case LOW -> 1;
        };
    }
}
