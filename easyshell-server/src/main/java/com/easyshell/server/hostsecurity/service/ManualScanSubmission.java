package com.easyshell.server.hostsecurity.service;

import com.easyshell.server.ai.model.dto.AiChatRequest;
import com.easyshell.server.hostsecurity.entity.HostSecurityScan;

import java.util.function.Supplier;

/**
 * The submission ledger copies the DTO and wraps the binding callback synchronously. Carry intent
 * across that call only, never in a serializable request field, prompt, header or idempotency key.
 * The registered run must still prove its committed scan binding before turn registration.
 */
public final class ManualScanSubmission {
    private record Intent(Long scan, Long actor, AiChatRequest request) {}
    private static final ThreadLocal<Intent> CURRENT = new ThreadLocal<>();

    private ManualScanSubmission() {}

    static <T> T submit(HostSecurityScan scan, AiChatRequest request, Supplier<T> submit) {
        if (CURRENT.get() != null) throw new IllegalStateException("Nested scan submission");
        CURRENT.set(new Intent(scan.getId(), scan.getActorUserId(), request));
        try {
            return submit.get();
        } finally {
            CURRENT.remove();
        }
    }

    public static Long consume(AiChatRequest request, Long actor) {
        var intent = CURRENT.get();
        if (intent == null) return null;
        CURRENT.remove();
        return intent.actor().equals(actor) && intent.request().equals(request) ? intent.scan() : null;
    }
}
