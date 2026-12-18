package com.easyshell.server.ai.knowledge;

import com.easyshell.server.common.exception.BusinessException;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.regex.Pattern;

/** Logical sections are immutable within a revision. Transport windows never renumber sections. */
final class KnowledgeChunker {
    static final int VERSION = 1;
    static final int WINDOW = 2_000;
    private static final int MAX_BLOCKS = 2_048;
    private static final int MAX_BYTES = 6_000_000;
    private static final Pattern HEADING = Pattern.compile("^ {0,3}(#{1,6})(?:\\h+|$)(.*)$", Pattern.DOTALL);
    private static final Pattern FENCE = Pattern.compile("^ {0,3}(`{3,}|~{3,})(.*)$", Pattern.DOTALL);
    static final Rule DEFAULT = new Rule("MARKDOWN", 2, null);

    record Rule(String mode, int headingLevel, String delimiter) {
        Rule {
            if (mode == null) mode = "MARKDOWN";
            switch (mode) {
                case "MARKDOWN" -> {
                    if (headingLevel < 1 || headingLevel > 6) throw invalid("KNOWLEDGE_INVALID_HEADING_LEVEL");
                    delimiter = null;
                }
                case "LINE", "LITERAL" -> {
                    if (delimiter == null || delimiter.isBlank()) throw invalid("KNOWLEDGE_DELIMITER_REQUIRED");
                    if (delimiter.length() > 32) throw invalid("DELIMITER_TOO_LONG");
                    if (mode.equals("LINE") && (delimiter.contains("\r") || delimiter.contains("\n"))) {
                        throw invalid("KNOWLEDGE_INVALID_LINE_DELIMITER");
                    }
                    headingLevel = 2;
                }
                case "NONE" -> {
                    headingLevel = 2;
                    delimiter = null;
                }
                default -> throw invalid("KNOWLEDGE_INVALID_SPLIT_MODE");
            }
        }

        String hash() {
            return digest(VERSION, mode, headingLevel, delimiter);
        }
    }

    record Block(int ordinal, String document, String title, int firstLine, int lastLine, String content) {
        List<String> headingPath() {
            return document.equals(title) ? List.of(title) : List.of(document, title);
        }

        String hash() {
            return digest(document, title, content);
        }
    }

    private final String text;
    private final Rule rule;
    private final List<Block> blocks = new ArrayList<>();
    private final long started = System.nanoTime();
    private String document;
    private String heading;
    private int start;
    private int firstLine = 1;

    private KnowledgeChunker(String title, String text, Rule rule) {
        this.document = title;
        this.text = text;
        this.rule = rule;
    }

    static List<Block> split(String title, String text, Rule rule) {
        if (text == null || text.isBlank()) throw invalid("KNOWLEDGE_ENTRY_CONTENT_REQUIRED");
        if (text.length() > 2_000_000 || text.getBytes(StandardCharsets.UTF_8).length > MAX_BYTES) {
            throw invalid("KNOWLEDGE_ENTRY_CONTENT_TOO_LONG");
        }
        var parser = new KnowledgeChunker(title, text, rule);
        switch (rule.mode()) {
            case "NONE" -> parser.finish(text.length());
            case "LITERAL" -> parser.literal();
            default -> parser.lines();
        }
        if (parser.blocks.isEmpty()) throw invalid("NO_KNOWLEDGE_BLOCKS");
        parser.checkTime();
        return List.copyOf(parser.blocks);
    }

    // Pre-document clients can store any nonblank text, including only separators or very many headings.
    static List<Block> compatible(String title, String text, Rule rule) {
        try {
            return split(title, text, rule);
        } catch (BusinessException failure) {
            if (!"TOO_MANY_KNOWLEDGE_BLOCKS".equals(failure.getErrorCode())
                    && !"NO_KNOWLEDGE_BLOCKS".equals(failure.getErrorCode())) throw failure;
            return split(title, text, new Rule("NONE", 2, null));
        }
    }

    private void literal() {
        String token = rule.delimiter();
        for (int end; (end = text.indexOf(token, start)) >= 0;) {
            finish(end);
            int next = end + token.length();
            firstLine += breaks(start, next);
            start = next;
            checkTime();
        }
        finish(text.length());
    }

    private void lines() {
        boolean markdown = rule.mode().equals("MARKDOWN");
        String fence = null;
        boolean beforeText = true;
        int line = 1;
        for (int pos = 0; pos < text.length(); line++) {
            if ((line & 1023) == 0) checkTime();
            int end = pos;
            while (end < text.length() && text.charAt(end) != '\n' && text.charAt(end) != '\r') end++;
            String raw = text.substring(pos, end);
            int next = end;
            if (next < text.length() && text.charAt(next) == '\r') next++;
            if (next < text.length() && text.charAt(next) == '\n') next++;

            var marker = FENCE.matcher(raw);
            if (marker.matches()) {
                String run = marker.group(1);
                String rest = marker.group(2);
                if (fence == null && (run.charAt(0) == '~' || !rest.contains("`"))) fence = run;
                else if (fence != null && run.startsWith(fence) && rest.isBlank()) fence = null;
            } else if (fence == null && !markdown && raw.equals(rule.delimiter())) {
                finish(pos);
                start = next;
                firstLine = line + 1;
            } else if (fence == null && markdown) {
                var match = HEADING.matcher(raw);
                if (match.matches()) {
                    int level = match.group(1).length();
                    String title = KnowledgeBaseService.headingTitle(match.group(2));
                    if (level == rule.headingLevel()) {
                        finish(pos);
                        heading = title;
                        firstLine = line;
                        start = next;
                    } else if (level == 1 && beforeText && !title.isBlank()) {
                        document = shortTitle(title);
                        start = next;
                        firstLine = line + 1;
                    }
                }
            }
            if (!raw.isBlank()) beforeText = false;
            pos = next;
        }
        finish(text.length());
        if (blocks.isEmpty() && markdown && heading == null) {
            start = 0;
            firstLine = 1;
            finish(text.length());
        }
    }

    private void finish(int end) {
        String body = text.substring(start, end);
        if (body.isBlank()) return;
        if (blocks.size() >= MAX_BLOCKS) throw invalid("TOO_MANY_KNOWLEDGE_BLOCKS");
        int ordinal = blocks.size() + 1;
        String title = heading;
        if (heading == null) {
            if (rule.mode().equals("LINE") || rule.mode().equals("LITERAL")) {
                title = body.lines().filter(s -> !s.isBlank()).findFirst().orElseThrow().strip();
            } else {
                title = rule.mode().equals("MARKDOWN") && end < text.length() ? "Introduction" : document;
            }
        }
        if (title.isBlank()) title = "Section " + ordinal;
        int last = firstLine + (heading == null ? 0 : 1) + breaks(start, end);
        if (body.endsWith("\n") || body.endsWith("\r")) last--;
        blocks.add(new Block(ordinal, document, shortTitle(title), firstLine, last, body));
    }

    private int breaks(int from, int to) {
        int count = 0;
        for (int i = from; i < to; i++) {
            char c = text.charAt(i);
            if (c == '\r' || c == '\n' && (i == 0 || text.charAt(i - 1) != '\r')) count++;
        }
        return count;
    }

    private void checkTime() {
        if (System.nanoTime() - started > 3_000_000_000L) throw invalid("KNOWLEDGE_PARSE_TIMEOUT");
    }

    private static String shortTitle(String title) {
        return title.substring(0, boundary(title, Math.min(title.length(), 255)));
    }

    static int boundary(String text, int offset) {
        if (offset > 0 && offset < text.length() && (Character.isLowSurrogate(text.charAt(offset))
                || text.charAt(offset - 1) == '\r' && text.charAt(offset) == '\n')) return offset - 1;
        return offset;
    }

    static int windowEnd(String content, int start) {
        int cap = start + WINDOW;
        if (cap >= content.length()) return content.length();
        // Prefer a paragraph edge, keeping short tables and fenced examples together.
        int edge = Math.max(content.lastIndexOf("\n\n", cap - 2) + 2,
                content.lastIndexOf("\r\n\r\n", cap - 4) + 4);
        if (edge > start + WINDOW / 3) return edge;
        int line = content.lastIndexOf('\n', cap - 1) + 1;
        return line > start + WINDOW / 2 ? line : boundary(content, cap);
    }

    static String digest(Object... values) {
        try {
            MessageDigest hash = MessageDigest.getInstance("SHA-256");
            for (Object value : values) {
                byte[] bytes = value == null ? null : value.toString().getBytes(StandardCharsets.UTF_8);
                hash.update(ByteBuffer.allocate(4).putInt(bytes == null ? -1 : bytes.length).array());
                if (bytes != null) hash.update(bytes);
            }
            return HexFormat.of().formatHex(hash.digest());
        } catch (NoSuchAlgorithmException missing) {
            throw new IllegalStateException(missing);
        }
    }

    private static BusinessException invalid(String code) {
        return BusinessException.coded(400, code);
    }
}
