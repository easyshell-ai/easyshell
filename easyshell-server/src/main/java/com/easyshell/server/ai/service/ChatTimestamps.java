package com.easyshell.server.ai.service;

import com.easyshell.server.common.time.StorageTime;

import java.time.LocalDateTime;

/** Format stored chat instants consistently in JSON and streaming responses. */
public final class ChatTimestamps {

    private ChatTimestamps() {
    }

    public static String toOffsetIso(LocalDateTime value) {
        return StorageTime.iso(value);
    }
}
