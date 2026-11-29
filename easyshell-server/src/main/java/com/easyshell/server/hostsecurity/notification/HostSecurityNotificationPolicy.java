package com.easyshell.server.hostsecurity.notification;

import com.easyshell.server.hostsecurity.model.HostSecuritySeverity;
import com.fasterxml.jackson.databind.JsonNode;

import java.util.EnumMap;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Typed notification policy from {@code ai_scheduled_task.security_policy_json.notifications}
 * (or {@code notifyPolicy}). Supports both:
 * <ul>
 *   <li>Per-severity channel routing: {@code {"channelsBySeverity":{"HIGH":["a","b"],"MEDIUM":["a"],"LOW":[]},"events":[...]}}
 *       (and legacy severity-map {@code {"HIGH":["a","b"],"MEDIUM":["a"]}}), where an empty list
 *       means board-only (no notification delivery) for that severity.</li>
 *   <li>Threshold routing: {@code {"minSeverity":"HIGH|MEDIUM|LOW","channels":[...],"events":[...]}}
 *       ({@code minimumSeverity} accepted as UI alias).</li>
 * </ul>
 */
public record HostSecurityNotificationPolicy(HostSecuritySeverity minSeverity,
                                             Set<String> channels,
                                             Set<String> events,
                                             Map<HostSecuritySeverity, Set<String>> channelsBySeverity) {

    private static final int MAX_CHANNELS = 8;

    public HostSecurityNotificationPolicy(HostSecuritySeverity minSeverity,
                                          Set<String> channels,
                                          Set<String> events) {
        this(minSeverity, channels, events, Map.of());
    }

    public static HostSecurityNotificationPolicy none() {
        return new HostSecurityNotificationPolicy(HostSecuritySeverity.HIGH, Set.of(),
                HostSecurityNotificationEvent.POLICY_EVENTS, Map.of());
    }

    /** Manual scans have no plan row; in-app is internal and safe, external delivery is opt-in. */
    public static HostSecurityNotificationPolicy inAppOnly() {
        return new HostSecurityNotificationPolicy(HostSecuritySeverity.HIGH, Set.of("inapp"),
                HostSecurityNotificationEvent.POLICY_EVENTS, Map.of());
    }

    public boolean allows(HostSecuritySeverity severity, String eventType) {
        if (severity == null || eventType == null || !events.contains(eventType)) return false;
        if (channelsBySeverity != null && !channelsBySeverity.isEmpty()) {
            Set<String> mapped = channelsBySeverity.get(severity);
            return mapped != null && !mapped.isEmpty();
        }
        return rank(severity) >= rank(minSeverity);
    }

    /** Exact channels to deliver for one (severity, eventType) pair. */
    public Set<String> channelsFor(HostSecuritySeverity severity, String eventType) {
        if (severity == null || eventType == null || !events.contains(eventType)) return Set.of();
        if (channelsBySeverity != null && !channelsBySeverity.isEmpty()) {
            Set<String> mapped = channelsBySeverity.get(severity);
            return mapped == null ? Set.of() : mapped;
        }
        return rank(severity) >= rank(minSeverity) ? channels : Set.of();
    }

    public static HostSecurityNotificationPolicy parse(JsonNode node) {
        if (node == null || node.isNull()) return none();
        if (!node.isObject()) return none();

        if (node.has("channelsBySeverity") && node.get("channelsBySeverity").isObject()) {
            Set<String> events = parseEvents(node.get("events"));
            return fromSeverityMap(node.get("channelsBySeverity"), events);
        }

        // H-3A legacy examples used {"MEDIUM":["telegram"]} as a threshold map.
        if (!node.has("minSeverity") && !node.has("minimumSeverity")
                && !node.has("channels") && !node.has("events")) {
            return parseLegacyThresholdMap(node);
        }

        JsonNode severityNode = node.has("minSeverity")
                ? node.get("minSeverity") : node.get("minimumSeverity");
        HostSecuritySeverity min = parseSeverity(severityNode, HostSecuritySeverity.HIGH);
        Set<String> channels = parseChannels(node.get("channels"));
        Set<String> events = parseEvents(node.get("events"));
        return new HostSecurityNotificationPolicy(min, channels, events, Map.of());
    }

    private static HostSecurityNotificationPolicy fromSeverityMap(JsonNode mapNode, Set<String> events) {
        HostSecuritySeverity min = null;
        Set<String> union = new LinkedHashSet<>();
        Map<HostSecuritySeverity, Set<String>> bySeverity = new EnumMap<>(HostSecuritySeverity.class);
        for (HostSecuritySeverity sev : HostSecuritySeverity.values()) {
            bySeverity.put(sev, Set.of());
        }
        var fields = mapNode.fields();
        while (fields.hasNext()) {
            var field = fields.next();
            HostSecuritySeverity severity = parseSeverity(field.getKey());
            if (severity == null) continue;
            Set<String> sevChannels = parseChannels(field.getValue());
            bySeverity.put(severity, sevChannels);
            if (!sevChannels.isEmpty()) {
                if (min == null || rank(severity) < rank(min)) min = severity;
                union.addAll(sevChannels);
            }
        }
        if (min == null) min = HostSecuritySeverity.HIGH;
        return new HostSecurityNotificationPolicy(min, Set.copyOf(union), events, Map.copyOf(bySeverity));
    }

    private static HostSecurityNotificationPolicy parseLegacyThresholdMap(JsonNode mapNode) {
        HostSecuritySeverity min = null;
        Set<String> union = new LinkedHashSet<>();
        var fields = mapNode.fields();
        while (fields.hasNext()) {
            var field = fields.next();
            HostSecuritySeverity severity = parseSeverity(field.getKey());
            if (severity == null) continue;
            if (min == null || rank(severity) < rank(min)) min = severity;
            union.addAll(parseChannels(field.getValue()));
        }
        if (min == null) min = HostSecuritySeverity.HIGH;
        return new HostSecurityNotificationPolicy(min, Set.copyOf(union),
                HostSecurityNotificationEvent.POLICY_EVENTS, Map.of());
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
