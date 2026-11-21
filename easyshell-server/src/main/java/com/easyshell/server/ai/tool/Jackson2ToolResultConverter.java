package com.easyshell.server.ai.tool;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.ai.tool.execution.ToolCallResultConverter;

import java.lang.reflect.Type;

/**
 * Tool results stay on the application's Jackson 2 mapper. Spring AI 2 serializes tool
 * results with Jackson 3 by default, which treats a Jackson 2 {@code JsonNode} field as a
 * POJO and loses its tree contents.
 */
public final class Jackson2ToolResultConverter implements ToolCallResultConverter {

    private static final ObjectMapper JSON = new ObjectMapper().findAndRegisterModules();

    @Override
    public String convert(Object result, Type returnType) {
        if (result == null) {
            return "";
        }
        if (result instanceof String text) {
            return text;
        }
        try {
            return JSON.writeValueAsString(result);
        } catch (Exception failure) {
            throw new IllegalStateException("无法序列化工具结果", failure);
        }
    }
}
