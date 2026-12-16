package com.easyshell.server.ai.experience;

import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.fasterxml.jackson.databind.JsonNode;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;

/** No trust, actor or source fields come from the language model. */
public record ExperienceLesson(String title, String subject, String symptom, String diagnosis,
                               String evidence, String action, String result, String limitations,
                               List<String> tags) {
    public static List<ExperienceLesson> parse(JsonNode array, SensitiveDataFilter filter) {
        if (array == null) return List.of(); // Pre-lessons summary response.
        if (!array.isArray() || array.size() > 12) throw new IllegalArgumentException("Invalid lessons");
        var lessons = new ArrayList<ExperienceLesson>();
        for (var item : array) {
            var title = text(item, "title", filter, 160);
            if (!item.isObject() || title.isBlank()) throw new IllegalArgumentException("Missing lesson title");
            var lesson = new ExperienceLesson(title, text(item, "subject", filter, 256),
                    text(item, "symptom", filter, 1024), text(item, "diagnosis", filter, 1024),
                    text(item, "evidence", filter, 1024), text(item, "action", filter, 1024),
                    text(item, "result", filter, 1024), text(item, "limitations", filter, 1024),
                    strings(item.get("tags"), filter));
            if (lesson.symptom.isBlank() && lesson.result.isBlank() && lesson.action.isBlank()) {
                throw new IllegalArgumentException("Empty lesson");
            }
            lessons.add(lesson);
        }
        return List.copyOf(lessons);
    }

    public static List<String> strings(JsonNode values, SensitiveDataFilter filter) {
        if (values == null || values.isNull()) return List.of();
        if (!values.isArray() || values.size() > 32) throw new IllegalArgumentException("Invalid list");
        var result = new ArrayList<String>();
        for (var value : values) {
            if (!value.isTextual() || value.textValue().length() > 512) {
                throw new IllegalArgumentException("Invalid list item");
            }
            result.add(filter.filter(value.textValue()).strip());
        }
        return List.copyOf(result);
    }

    private static String text(JsonNode item, String key, SensitiveDataFilter filter, int limit) {
        var value = item.get(key);
        if (value == null || value.isNull()) return "";
        if (!value.isTextual() || value.textValue().length() > limit) {
            throw new IllegalArgumentException("Invalid lesson field");
        }
        return filter.filter(value.textValue()).strip();
    }

    public String markdown(String reference) {
        return "## " + inline(title) + "\n"
                + "Subject: " + inline(subject) + "\n"
                + "Symptom: " + inline(symptom) + "\n"
                + "Assessment: " + inline(diagnosis) + "\n"
                + "Evidence: " + inline(evidence) + "\n"
                + "Action: " + inline(action) + "\n"
                + "Result: " + inline(result) + "\n"
                + "Limitations: " + inline(limitations) + "\n"
                + "Tags: " + inline(String.join(", ", tags)) + "\n"
                + "Source: " + inline(reference);
    }

    static String inline(String text) {
        if (text == null || text.isBlank()) return "—";
        return text.strip().replaceAll("[\\p{Cc}\\p{Zl}\\p{Zp}]+", " ")
                .replace("\\", "\\\\").replace("#", "\\#").replace("`", "\\`")
                .replace("<", "&lt;").replace(">", "&gt;").replace("[", "\\[");
    }

    public static String digest(String text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
