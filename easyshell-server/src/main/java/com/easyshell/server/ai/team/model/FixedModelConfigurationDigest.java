package com.easyshell.server.ai.team.model;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;

/** Shared runtime/factory canonical contract v1: ordered UTF-8 length-prefixed fields, null=-1:. */
public final class FixedModelConfigurationDigest {
    private FixedModelConfigurationDigest() { }

    /** configurationDigest itself is excluded; callers may use 64 zeroes while assembling a snapshot. */
    public static String compute(FixedModelConfiguration c) {
        StringBuilder canonical = new StringBuilder();
        for (Object value : new Object[]{"team-fixed-openai-v1", c.provider(), c.model(), c.baseUrl(), c.chatCompletionsPath(),
                c.temperature(), c.topP(), c.connectTimeout().toNanos(), c.readTimeout().toNanos(), c.overallTimeout().toNanos(),
                c.maxAttempts(), c.maxOutputTokens(), c.credential().opaqueReference(), c.credential().version()}) {
            if (value == null) canonical.append("-1:");
            else {
                String text = value.toString();
                canonical.append(text.getBytes(StandardCharsets.UTF_8).length).append(':').append(text);
            }
        }
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(canonical.toString().getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException impossible) { throw new IllegalStateException("SHA-256 unavailable"); }
    }

    public static void requireValid(FixedModelConfiguration configuration) {
        if (!compute(configuration).equals(configuration.configurationDigest())) throw new IllegalArgumentException("Configuration digest mismatch");
    }
}
