package com.easyshell.server.ai.service;

import com.easyshell.server.common.exception.BusinessException;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;

import java.util.List;
import java.util.Map;

/** Null is unknown. A zero tool limit explicitly disables client function calls. */
public record ModelCapabilities(Integer maxTools, Integer contextWindow, Integer maxOutputTokens,
                                Boolean imageInput, Boolean pdfInput, Boolean chat) {
    public static final ModelCapabilities UNKNOWN = new ModelCapabilities(null, null, null, null, null, null);
    private static final ObjectReader PARAMS = new ObjectMapper().readerForMapOf(Object.class)
            .with(JsonParser.Feature.STRICT_DUPLICATE_DETECTION).with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    static Map<String, Object> parameters(String raw) {
        if (raw == null || raw.isBlank()) return Map.of();
        try {
            Map<String, Object> params = PARAMS.readValue(raw);
            if (params != null) return params;
        } catch (JsonProcessingException invalid) {
            throw BusinessException.coded(400, "INVALID_MODEL_PARAMETERS");
        }
        throw BusinessException.coded(400, "INVALID_MODEL_PARAMETERS");
    }

    static Boolean chatSupport(Map<String, Object> params) {
        var value = params.get("chat");
        if (value == null || value instanceof Boolean) return (Boolean) value;
        throw BusinessException.coded(400, "INVALID_MODEL_CHAT_SUPPORT");
    }

    static boolean permitsChat(String paramsJson, String capabilitiesJson) {
        return !Boolean.FALSE.equals(chatSupport(parameters(paramsJson)))
                && !Boolean.FALSE.equals(discovered(capabilitiesJson).chat());
    }

    static ModelCapabilities discovered(String raw) {
        if (raw == null || raw.isBlank()) return UNKNOWN;
        try {
            var data = PARAMS.readTree(raw);
            return new ModelCapabilities(limit(data.path("maxTools"), 0),
                    limit(data.path("contextWindow"), 1), limit(data.path("maxOutputTokens"), 1),
                    flag(data.path("imageInput")), flag(data.path("pdfInput")), flag(data.path("chat")));
        } catch (JsonProcessingException legacy) {
            return UNKNOWN;
        }
    }

    static ModelCapabilities anthropic(JsonNode model) {
        var features = model.path("capabilities");
        return new ModelCapabilities(null, limit(model.path("max_input_tokens"), 1), limit(model.path("max_tokens"), 1),
                flag(features.at("/image_input/supported")), flag(features.at("/pdf_input/supported")), null);
    }

    private static Integer limit(JsonNode value, int minimum) {
        return value.isIntegralNumber() && value.canConvertToInt() && value.intValue() >= minimum ? value.intValue() : null;
    }

    private static Boolean flag(JsonNode value) {
        return value.isBoolean() ? value.booleanValue() : null;
    }

    ModelCapabilities restrictedBy(Integer tools, Integer window, Integer output, Boolean chatSupport) {
        return new ModelCapabilities(min(maxTools, tools), min(contextWindow, window), min(maxOutputTokens, output),
                imageInput, pdfInput, Boolean.FALSE.equals(chat) || chatSupport == null ? chat : chatSupport);
    }

    private static Integer min(Integer discovered, Integer configured) {
        if (discovered == null) return configured;
        if (configured == null) return discovered;
        return Math.min(discovered, configured);
    }

    public void requireSupportedMedia(List<Message> messages) {
        if (!Boolean.FALSE.equals(imageInput) && !Boolean.FALSE.equals(pdfInput)) return;
        for (var message : messages) {
            if (!(message instanceof UserMessage user)) continue;
            for (var media : user.getMedia()) {
                var type = media.getMimeType();
                if (Boolean.FALSE.equals(imageInput) && "image".equalsIgnoreCase(type.getType())) {
                    throw new UnsupportedMedia("image");
                }
                if (Boolean.FALSE.equals(pdfInput) && "application/pdf".equalsIgnoreCase(type.toString())) {
                    throw new UnsupportedMedia("PDF");
                }
            }
        }
    }

    public static final class UnsupportedMedia extends RuntimeException {
        private UnsupportedMedia(String kind) {
            super("The selected model does not support " + kind + " input. Choose a compatible model.");
        }
    }
}
