package com.easyshell.server.workflow.node;

import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.fasterxml.jackson.databind.ObjectMapper;


/**
 * Structured output parser for LLM and classifier nodes (Workflow 2.1).
 *
 * <p>Model responses often wrap JSON in Markdown fences. Strip only the wrapper
 * and parse with Jackson. Do not infer meaning or repair silently. The caller
 * chooses whether to attempt repair or reject the output.</p>
 */
final class AiStructuredOutput {

    private AiStructuredOutput() {
    }

    /** Remove a json or plain Markdown fence only when it wraps the entire response, preserving the enclosed content. */
    static String stripCodeFences(String text) {
        if (text == null) {
            return "";
        }
        String trimmed = text.trim();
        if (!trimmed.startsWith("```")) {
            return trimmed;
        }
        int firstNewline = trimmed.indexOf('\n');
        if (firstNewline < 0) {
            return trimmed;
        }
        String body = trimmed.substring(firstNewline + 1);
        int closing = body.lastIndexOf("```");
        if (closing >= 0) {
            body = body.substring(0, closing);
        }
        return body.trim();
    }

    /** Parse with Jackson into generic Java values (map, list, or scalar). Empty or invalid JSON throws. */
    static Object parseJson(String text, ObjectMapper objectMapper) throws Exception {
        String json = stripCodeFences(text);
        if (json.isBlank()) {
            throw new IllegalArgumentException("模型返回为空，无法解析 JSON");
        }
        return objectMapper.readValue(json, Object.class);
    }

    /** Model display label for the output: provider/model, or default when both are absent. */
    static String modelLabel(String provider, String model) {
        boolean noProvider = provider == null || provider.isBlank() || "default".equals(provider);
        boolean noModel = model == null || model.isBlank() || "default".equals(model);
        if (noProvider && noModel) {
            return "default";
        }
        String resolvedProvider = noProvider ? "default" : provider.trim();
        String resolvedModel = noModel ? "default" : model.trim();
        return resolvedProvider + "/" + resolvedModel;
    }

    /**
     * Redact nested string values with {@link SensitiveDataFilter} rather than a
     * second masking implementation. Parse the original response first so masking
     * cannot damage its JSON structure.
     */
    static Object maskJson(Object value, SensitiveDataFilter filter) {
        return filter.filterJson(value);
    }

    /** Output instructions and optional schema hint appended to the system prompt in JSON mode. */
    static String jsonInstruction(String jsonSchema) {
        StringBuilder sb = new StringBuilder();
        sb.append("输出格式硬性要求：只输出一个合法的 JSON 值，不要输出 Markdown 代码块、")
                .append("解释文字或前后缀。");
        if (jsonSchema != null && !jsonSchema.isBlank()) {
            sb.append("\nJSON 必须符合以下 JSON Schema（仅作为输出约束，不会在服务端二次校验）：\n")
                    .append(jsonSchema.trim());
        }
        return sb.toString();
    }
}
