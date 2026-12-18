package com.easyshell.server.ai.security;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Redact passwords, API keys, tokens, and private keys before sending text to an AI model.
 */
@Slf4j
@Component
public class SensitiveDataFilter {

    private static final String MASK = "***";
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(com.fasterxml.jackson.core.JsonParser.Feature.STRICT_DUPLICATE_DETECTION);

    private static final Pattern SENSITIVE_FIELD = Pattern.compile(
            "(?i)(password|passwd|pwd|secret|token|api[_-]?key|access[_-]?key|private[_-]?key|credential)" );

    private static final int MAX_JSON_FIELD_LENGTH = 4096;
    private static final int MAX_JSON_VALUE_DEPTH = 256;

    /** Structured field names carry context that is lost when values are filtered alone. */
    public boolean isSensitiveField(String name) {
        return name != null && SENSITIVE_FIELD.matcher(name).find();
    }

    public Object filterField(String name, Object value) {
        return isSensitiveField(name) && value != null ? MASK : value;
    }

    private static final List<String> CONNECTION_SCHEMES =
            List.of("mysql", "postgresql", "postgres", "jdbc");
    private static final int MAX_CONNECTION_CREDENTIAL = 256;

    private static final List<Pattern> PATTERNS = List.of(
            // password=xxx, passwd:xxx, pwd=xxx (key-value pairs, various delimiters)
            Pattern.compile(
                    "(?i)(password|passwd|pwd|secret|token|api[_-]?key|access[_-]?key|auth[_-]?token)\\s*[=:]\\s*['\"]?([^\\s'\"&;,}{\\]]+)",
                    Pattern.MULTILINE),

            // Bearer tokens
            Pattern.compile("(?i)(Bearer)\\s+([A-Za-z0-9\\-._~+/]+=*)", Pattern.MULTILINE),

            // OpenAI API keys: sk-...
            Pattern.compile("(sk-[A-Za-z0-9]{20,})", Pattern.MULTILINE),

            // AWS access keys: AKIA...
            Pattern.compile("(AKIA[A-Z0-9]{16})", Pattern.MULTILINE),

            // Generic hex/base64 tokens that look like secrets (32+ chars hex, or long base64)
            Pattern.compile("(?i)(api[_-]?key|secret[_-]?key|private[_-]?key)\\s*[=:]\\s*['\"]?([A-Za-z0-9+/=]{32,})",
                    Pattern.MULTILINE)
    );

    /**
     * Redact sensitive information from text.
     *
     * @param text original text
     * @return redacted text
     */
    public String filter(String text) {
        return evidence(text).text();
    }

    public record Evidence(String text, boolean retained) {}

    /** A fail-closed redaction is safe to display, but cannot prove a complete observation. */
    public Evidence evidence(String text) {
        if (text == null || text.isEmpty()) {
            return new Evidence(text, false);
        }

        String trimmed = text.trim();
        if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
            try {
                Object parsed = JSON.readerFor(Object.class)
                        .with(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                        .readValue(trimmed);
                var retention = new Retention();
                Object value = filterJson(parsed, retention);
                return new Evidence(JSON.writeValueAsString(value), retention.complete);
            } catch (Exception e) {
                // Never return malformed or ambiguous JSON containing unfiltered data.
                return new Evidence(MASK, false);
            }
        }
        return textEvidence(text);
    }

    /** Redact known plain text without interpreting opening brackets as a JSON document. */
    public Evidence textEvidence(String text) {
        if (text == null || text.isEmpty()) return new Evidence(text, false);
        String filtered = maskPrivateKeyBlocks(maskQuotedJsonFields(text));
        filtered = maskExports(maskConnectionStrings(filtered));
        int replacements = 0;

        for (Pattern pattern : PATTERNS) {
            var matcher = pattern.matcher(filtered);
            if (matcher.find()) {
                String before = filtered;
                filtered = applyPattern(filtered, pattern);
                if (!filtered.equals(before)) {
                    replacements++;
                }
            }
        }

        if (replacements > 0) {
            log.debug("Filtered sensitive data: {} pattern(s) matched", replacements);
        }

        return new Evidence(filtered, !filtered.isBlank() && !MASK.equals(filtered.strip()));
    }

    private String maskQuotedJsonFields(String text) {
        StringBuilder result = new StringBuilder();
        int copied = 0;
        int cursor = 0;
        while (cursor < text.length()) {
            if (text.charAt(cursor) != '"') {
                cursor++;
                continue;
            }
            int keyStart = cursor;
            int keyEnd = jsonStringEnd(text, cursor);
            if (keyEnd < 0) break;
            cursor = keyEnd;
            int colon = skipWhitespace(text, cursor);
            if (colon == text.length() || text.charAt(colon) != ':') continue;
            // Bound field-name decoding; ambiguous oversized fields fail closed.
            if (keyEnd - keyStart > MAX_JSON_FIELD_LENGTH) return MASK;
            String name;
            try {
                name = JSON.readValue(text.substring(keyStart, keyEnd), String.class);
            } catch (Exception ignored) {
                return MASK;
            }
            if (!isSensitiveField(name)) continue;
            int valueStart = skipWhitespace(text, colon + 1);
            int valueEnd = jsonValueEnd(text, valueStart);
            if (valueEnd < 0) {
                // An incomplete/mismatched value has no trustworthy boundary: discard the tail.
                result.append(text, copied, valueStart).append('"').append(MASK).append('"');
                return result.toString();
            }
            if (!text.substring(valueStart, valueEnd).trim().equals("null")) {
                result.append(text, copied, valueStart).append('"').append(MASK).append('"');
                copied = valueEnd;
            }
            cursor = valueEnd;
        }
        result.append(text, copied, text.length());
        return result.toString();
    }

    private static int skipWhitespace(String text, int cursor) {
        while (cursor < text.length() && Character.isWhitespace(text.charAt(cursor))) cursor++;
        return cursor;
    }

    /** Exclusive closing quote position, scanning each escape once without regex backtracking. */
    private static int jsonStringEnd(String text, int start) {
        for (int cursor = start + 1; cursor < text.length(); cursor++) {
            char ch = text.charAt(cursor);
            if (ch == '\\') cursor++;
            else if (ch == '"') return cursor + 1;
        }
        return -1;
    }

    /** Locate a value span only; never deserialize or evaluate embedded objects or arrays. */
    private static int jsonValueEnd(String text, int start) {
        if (start == text.length()) return -1;
        char first = text.charAt(start);
        if (first == '"') return jsonStringEnd(text, start);
        if (first != '{' && first != '[') {
            int cursor = start;
            while (cursor < text.length() && text.charAt(cursor) != ','
                    && text.charAt(cursor) != '}' && text.charAt(cursor) != ']') cursor++;
            return cursor == start ? -1 : cursor;
        }
        char[] closings = new char[MAX_JSON_VALUE_DEPTH];
        int depth = 0;
        for (int cursor = start; cursor < text.length(); cursor++) {
            char ch = text.charAt(cursor);
            if (ch == '"') {
                int end = jsonStringEnd(text, cursor);
                if (end < 0) return -1;
                cursor = end - 1;
            } else if (ch == '{' || ch == '[') {
                if (depth == closings.length) return -1;
                closings[depth++] = ch == '{' ? '}' : ']';
            } else if (ch == '}' || ch == ']') {
                if (ch != closings[depth - 1]) return -1;
                if (--depth == 0) return cursor + 1;
            }
        }
        return -1;
    }

    /** Filter structured data before serialization, including keys and sensitive fields. */
    public Object filterJson(Object value) {
        return filterJson(value, new Retention());
    }

    private static final class Retention {
        boolean complete = true;
    }

    private Object filterJson(Object value, Retention retention) {
        if (value instanceof String text) {
            var masked = evidence(text);
            if (!text.isBlank() && !masked.retained()) retention.complete = false;
            return masked.text();
        }
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> result = new LinkedHashMap<>();
            for (var entry : map.entrySet()) {
                String name = String.valueOf(entry.getKey());
                String safeName = (String) filterJson(name, retention);
                if (result.containsKey(safeName)) {
                    throw new IllegalArgumentException("Filtered JSON keys conflict");
                }
                Object item = entry.getValue();
                result.put(safeName, isSensitiveField(name) && item != null ? MASK : filterJson(item, retention));
            }
            return result;
        }
        if (value instanceof List<?> list) {
            List<Object> result = new ArrayList<>();
            for (Object item : list) {
                result.add(filterJson(item, retention));
            }
            return result;
        }
        return value;
    }


    /**
     * Mask PEM private-key blocks with a linear scan. The previous regex used an
     * unbounded lazy body and could backtrack polynomially on hostile AI text.
     */
    private String maskPrivateKeyBlocks(String text) {
        StringBuilder result = new StringBuilder(text.length());
        int cursor = 0;
        while (cursor < text.length()) {
            int begin = text.indexOf("-----BEGIN", cursor);
            if (begin < 0) {
                result.append(text, cursor, text.length());
                break;
            }
            int beginLineEnd = text.indexOf('\n', begin);
            if (beginLineEnd < 0) {
                result.append(text, cursor, text.length());
                break;
            }
            String beginLine = text.substring(begin, beginLineEnd);
            if (!beginLine.contains("PRIVATE") || !beginLine.contains("KEY")) {
                result.append(text, cursor, beginLineEnd + 1);
                cursor = beginLineEnd + 1;
                continue;
            }
            int end = text.indexOf("-----END", beginLineEnd + 1);
            if (end < 0) {
                // An incomplete private-key block must not leave key material visible.
                result.append(text, cursor, begin);
                result.append("-----BEGIN PRIVATE KEY-----\n").append(MASK)
                        .append("\n-----END PRIVATE KEY-----");
                return result.toString();
            }
            int endLineEnd = text.indexOf('\n', end);
            if (endLineEnd < 0) {
                endLineEnd = text.length();
            }
            String endLine = text.substring(end, endLineEnd);
            if (!endLine.contains("PRIVATE") || !endLine.contains("KEY")) {
                result.append(text, cursor, beginLineEnd + 1);
                cursor = beginLineEnd + 1;
                continue;
            }
            result.append(text, cursor, begin);
            result.append("-----BEGIN PRIVATE KEY-----\n").append(MASK)
                    .append("\n-----END PRIVATE KEY-----");
            cursor = endLineEnd;
        }
        return result.toString();
    }


    private String maskConnectionStrings(String text) {
        StringBuilder result = new StringBuilder(text.length());
        int cursor = 0;
        int copied = 0;
        while (cursor < text.length()) {
            int schemeLength = schemeLengthAt(text, cursor);
            if (schemeLength == 0) {
                cursor++;
                continue;
            }
            int userStart = cursor + schemeLength;
            int userLimit = Math.min(text.length(), userStart + MAX_CONNECTION_CREDENTIAL);
            int colon = -1;
            for (int i = userStart; i < userLimit; i++) {
                if (text.charAt(i) == ':') {
                    colon = i;
                    break;
                }
            }
            int at = -1;
            if (colon > userStart) {
                int atLimit = Math.min(text.length(), colon + 1 + MAX_CONNECTION_CREDENTIAL);
                for (int i = colon + 1; i < atLimit; i++) {
                    char ch = text.charAt(i);
                    if (ch == '@') {
                        at = i;
                        break;
                    }
                    if (Character.isWhitespace(ch)) {
                        break;
                    }
                }
            }
            if (colon <= userStart || at <= colon + 1) {
                cursor++;
                continue;
            }
            result.append(text, copied, colon + 1).append(MASK).append('@');
            copied = at + 1;
            cursor = at + 1;
        }
        result.append(text, copied, text.length());
        return result.toString();
    }

    private static int schemeLengthAt(String text, int index) {
        for (String scheme : CONNECTION_SCHEMES) {
            int after = index + scheme.length();
            if (after + 3 <= text.length()
                    && text.regionMatches(true, index, scheme, 0, scheme.length())
                    && text.charAt(after) == ':' && text.charAt(after + 1) == '/'
                    && text.charAt(after + 2) == '/') {
                return scheme.length() + 3;
            }
        }
        return 0;
    }

    private String maskExports(String text) {
        StringBuilder result = new StringBuilder(text.length());
        int start = 0;
        while (start <= text.length()) {
            int newline = text.indexOf('\n', start);
            int end = newline < 0 ? text.length() : newline;
            result.append(maskExportLine(text.substring(start, end)));
            if (newline < 0) {
                break;
            }
            result.append('\n');
            start = newline + 1;
        }
        return result.toString();
    }

    private String maskExportLine(String line) {
        int cursor = 0;
        StringBuilder result = null;
        while (cursor < line.length()) {
            int exportAt = indexOfIgnoreCase(line, "export", cursor);
            if (exportAt < 0) {
                break;
            }
            boolean boundary = exportAt == 0
                    || (!Character.isLetterOrDigit(line.charAt(exportAt - 1)) && line.charAt(exportAt - 1) != '_');
            int i = exportAt + 6;
            if (!boundary || i >= line.length() || !Character.isWhitespace(line.charAt(i))) {
                cursor = exportAt + 6;
                continue;
            }
            while (i < line.length() && Character.isWhitespace(line.charAt(i))) i++;
            int nameStart = i;
            while (i < line.length() && (Character.isLetterOrDigit(line.charAt(i)) || line.charAt(i) == '_')) i++;
            if (i == nameStart) {
                cursor = exportAt + 6;
                continue;
            }
            String name = line.substring(nameStart, i).toUpperCase(Locale.ROOT);
            if (!(name.contains("PASSWORD") || name.contains("SECRET") || name.contains("TOKEN")
                    || name.contains("KEY") || name.contains("CREDENTIAL"))) {
                cursor = exportAt + 6;
                continue;
            }
            while (i < line.length() && Character.isWhitespace(line.charAt(i))) i++;
            if (i >= line.length() || line.charAt(i) != '=') {
                cursor = exportAt + 6;
                continue;
            }
            i++;
            while (i < line.length() && Character.isWhitespace(line.charAt(i))) i++;
            if (i < line.length() && (line.charAt(i) == '\'' || line.charAt(i) == '"')) i++;
            int valueStart = i;
            while (i < line.length() && !Character.isWhitespace(line.charAt(i))
                    && line.charAt(i) != '\'' && line.charAt(i) != '"') i++;
            if (i == valueStart) {
                cursor = exportAt + 6;
                continue;
            }
            if (result == null) {
                result = new StringBuilder(line.length());
            }
            result.append(line, cursor, valueStart).append(MASK);
            cursor = i;
        }
        if (result == null) {
            return line;
        }
        result.append(line, cursor, line.length());
        return result.toString();
    }

    private static int indexOfIgnoreCase(String text, String needle, int from) {
        int limit = text.length() - needle.length();
        for (int i = Math.max(0, from); i <= limit; i++) {
            if (text.regionMatches(true, i, needle, 0, needle.length())) {
                return i;
            }
        }
        return -1;
    }

    private String applyPattern(String text, Pattern pattern) {
        var matcher = pattern.matcher(text);
        StringBuilder sb = new StringBuilder();

        while (matcher.find()) {
            String replacement;

            if (pattern.pattern().contains("Bearer")) {
                // Bearer token → keep prefix
                replacement = matcher.group(1) + " " + MASK;
            } else if (pattern.pattern().contains("sk-")) {
                // OpenAI key → mask
                replacement = "sk-" + MASK;
            } else if (pattern.pattern().contains("AKIA")) {
                // AWS key → mask
                replacement = "AKIA" + MASK;
            } else if (matcher.groupCount() >= 2) {
                // Key-value pairs → keep key, mask value
                replacement = matcher.group(1) + "=" + MASK;
            } else {
                replacement = MASK;
            }

            matcher.appendReplacement(sb, java.util.regex.Matcher.quoteReplacement(replacement));
        }
        matcher.appendTail(sb);
        return sb.toString();
    }
}
