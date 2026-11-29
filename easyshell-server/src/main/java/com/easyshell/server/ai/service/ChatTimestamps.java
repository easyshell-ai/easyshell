package com.easyshell.server.ai.service;

import java.time.LocalDateTime;
import java.time.ZoneId;

/**
 * Formats JVM-local {@link LocalDateTime} audit/entity timestamps with the server's explicit
 * zone offset so browsers in another timezone (e.g. Asia/Shanghai +08:00 talking to an
 * Asia/Tokyo +09:00 server) never misread naive LocalDateTime strings as local browser time.
 */
public final class ChatTimestamps {

    private ChatTimestamps() {
    }

    public static String toOffsetIso(LocalDateTime value) {
        return toOffsetIso(value, ZoneId.systemDefault());
    }

    static String toOffsetIso(LocalDateTime value, ZoneId zone) {
        if (value == null) {
            return null;
        }
        return value.atZone(zone).toOffsetDateTime().toString();
    }
}
