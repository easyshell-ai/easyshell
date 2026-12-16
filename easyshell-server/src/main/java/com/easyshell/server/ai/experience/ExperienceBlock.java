package com.easyshell.server.ai.experience;

import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.common.exception.BusinessException;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;

/** A logical lesson may span several transport windows, never another source. */
record ExperienceBlock(String kind, long id, String title, String content, String revision,
                       Map<String, Object> facts) {
    private static final Pattern RESTRICTED = Pattern.compile(
            "(?iu)authorization|approval[ _-]?id|grant[ _-]?id|auth[ _-]?id|credential|parameters?|"
                    + "execution_json|script[ _-]?(?:body|args|content)|private[ _-]?key|授权|审批编号|://\\S+@");

    static String label(String text, SensitiveDataFilter filter) {
        if (text == null || text.isBlank()) return null;
        if (RESTRICTED.matcher(text).find() || filter.isSensitiveField(text)) return "[redacted]";
        return filter.filter(text);
    }

    static String key(String value, SensitiveDataFilter filter) {
        return value != null && value.matches("[\\p{L}\\p{N}._%-]{1,64}") && value.equals(label(value, filter))
                ? value : null;
    }

    static ExperienceBlock of(String kind, long id, ExperienceLesson lesson, String reference,
                              String version, Map<String, Object> facts) {
        var content = lesson.markdown(reference);
        return new ExperienceBlock(kind, id, ExperienceLesson.inline(lesson.title()), content,
                ExperienceLesson.digest(version + "\n" + content), Map.copyOf(facts));
    }

    String ref() {
        return "experience:" + kind + ":" + id + ":" + revision;
    }

    Map<String, Object> hit() {
        var result = metadata();
        result.put("snippet", content.substring(0, end(0, 480)));
        return result;
    }

    Map<String, Object> read(String cursor) {
        int offset = 0;
        if (cursor != null && !cursor.isEmpty()) {
            if (!cursor.matches("[0-9a-f]{64}:[1-9][0-9]{0,8}") || !cursor.startsWith(revision + ":")) {
                throw new BusinessException(400, "Invalid experience cursor");
            }
            offset = Integer.parseInt(cursor.substring(65));
            if (offset >= content.length() || Character.isLowSurrogate(content.charAt(offset))) {
                throw new BusinessException(400, "Invalid experience offset");
            }
        }
        int end = end(offset, 3200);
        var result = metadata();
        result.put("content", content.substring(offset, end));
        result.put("status", "HIT");
        result.put("complete", end == content.length());
        result.put("nextCursor", end == content.length() ? null : revision + ":" + end);
        return result;
    }

    private int end(int offset, int size) {
        int end = Math.min(content.length(), offset + size);
        if (Character.isHighSurrogate(content.charAt(end - 1))) end--;
        return end;
    }

    private Map<String, Object> metadata() {
        var result = new LinkedHashMap<>(facts);
        result.put("blockRef", ref());
        result.put("title", title);
        result.put("source", "experience");
        result.put("experienceKind", kind);
        result.put("revision", revision);
        return result;
    }
}
