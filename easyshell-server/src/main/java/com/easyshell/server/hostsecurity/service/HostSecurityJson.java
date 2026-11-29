package com.easyshell.server.hostsecurity.service;

import com.easyshell.server.common.exception.BusinessException;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Locale;

/** Small shared helpers for server-owned digests and bounded JSON columns. */
final class HostSecurityJson {
    static final int MAX_JSON_LENGTH = 64 * 1024;
    static final int MAX_TEXT_LENGTH = 65_535;

    private HostSecurityJson() {
    }

    static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException failure) {
            throw new IllegalStateException("SHA-256 unavailable", failure);
        }
    }

    static String normalize(String value) {
        return value == null ? "" : value.trim().replaceAll("\\s+", " ").toLowerCase(Locale.ROOT);
    }

    static String toJson(ObjectMapper mapper, Object value) {
        if (value == null) return null;
        try {
            String json = mapper.writeValueAsString(value);
            if (json.length() > MAX_JSON_LENGTH) {
                throw new BusinessException(400, "JSON payload is too large");
            }
            return json;
        } catch (JsonProcessingException failure) {
            throw new BusinessException(400, "Invalid JSON payload");
        }
    }

    static JsonNode readTree(ObjectMapper mapper, String json) {
        if (json == null || json.isBlank()) return null;
        try {
            return mapper.readTree(json);
        } catch (JsonProcessingException failure) {
            return null;
        }
    }
}
