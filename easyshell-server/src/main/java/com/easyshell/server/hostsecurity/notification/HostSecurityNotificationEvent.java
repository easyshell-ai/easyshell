package com.easyshell.server.hostsecurity.notification;

import com.easyshell.server.hostsecurity.model.HostSecuritySeverity;

import java.util.Set;

/**
 * Minimal event published after a business transaction commits. The notification subsystem
 * reads the plan policy and builds its own bounded external text; this event deliberately
 * carries only identity, severity and a short summary, never descriptions, scripts or logs.
 *
 * <p>{@code eventId} is stable for one business event; {@code dedupeKey} is the per-channel
 * uniqueness boundary. Both survive replay and repeated observation.</p>
 */
public record HostSecurityNotificationEvent(
        String eventId,
        String dedupeKey,
        Long scanId,
        Long findingId,
        HostSecuritySeverity severity,
        String eventType,
        String summary,
        Long actorUserId) {

    public static final String FINDING_NEW = "FINDING_NEW";
    public static final String FINDING_REOPENED = "FINDING_REOPENED";
    public static final String NEEDS_REVIEW = "NEEDS_REVIEW";
    public static final String SCAN_FAILED = "SCAN_FAILED";
    public static final String SCAN_PARTIAL = "SCAN_PARTIAL";

    /** Internal lifecycle facts; they are published but not routable in the first policy contract. */
    public static final String FINDING_RESOLVED = "FINDING_RESOLVED";
    public static final String SCAN_COMPLETED = "SCAN_COMPLETED";

    /** Only these event names may be configured in a plan's notifications.events. */
    public static final Set<String> POLICY_EVENTS = Set.of(
            FINDING_NEW, FINDING_REOPENED, NEEDS_REVIEW, SCAN_FAILED, SCAN_PARTIAL);

    public static HostSecurityNotificationEvent finding(String eventId, String dedupeKey,
                                                        Long scanId, Long findingId,
                                                        HostSecuritySeverity severity,
                                                        String eventType, String summary,
                                                        Long actorUserId) {
        return new HostSecurityNotificationEvent(eventId, dedupeKey, scanId, findingId,
                severity, eventType, summary, actorUserId);
    }

    public static HostSecurityNotificationEvent scan(String eventId, String dedupeKey,
                                                     Long scanId, HostSecuritySeverity severity,
                                                     String eventType, String summary,
                                                     Long actorUserId) {
        return new HostSecurityNotificationEvent(eventId, dedupeKey, scanId, null,
                severity, eventType, summary, actorUserId);
    }
}
