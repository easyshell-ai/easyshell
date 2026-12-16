package com.easyshell.server.ai.knowledge.external;

import com.easyshell.server.ai.security.SensitiveDataFilter;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.Normalizer;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;

/** Only bounded, displayable text survives the exchange. A page is inserted and evicted atomically. */
final class ExternalExcerpts {
    static final int LIMIT = 5;
    private static final int MAX_PAGES = 128;
    private static final int PER_ACTOR = 8;
    private static final long TTL = Duration.ofMinutes(10).toNanos();
    private static final Pattern REF = Pattern.compile("(external:[a-f0-9]{32})\\.[0-4]");
    private static final Pattern RESTRICTED = Pattern.compile(
            "(?im)[\\p{Cf}\\p{Cs}<>\\\\@{}]|[\\p{Cc}&&[^\\t\\n\\r]]|//|\\]\\(|www\\.|\\.[a-z]{2,16}\\b"
            + "|(?:https?|ftp|file|data|mailto|javascript):|\\b(?:[0-9]{1,3}\\.){3}[0-9]{1,3}\\b"
            + "|authorization|bearer|cookie|basic\\s+[a-z0-9+/]{8}|(?:auth|key)\\h*[:=]"
            + "|private[ _-]?key|(?:api|access|secret)[ _-]?key|password|passwd"
            + "|pwd\\b|credential|secret|token|signature|-----begin|密码|密钥|令牌|口令|憑證|密碼"
            + "|(?:sk[-_]|gh[pousr]_|github_pat_|akia|xox[baprs]-)[a-z0-9]|[a-z0-9_+/=-]{32}"
            + "|^\\h*(?:\\d{4}-\\d\\d-\\d\\d[T ]\\d\\d:\\d\\d|\\[?(?:TRACE|DEBUG|INFO|WARN|ERROR)\\b)");

    private final Map<String, Page> pages = new LinkedHashMap<>();
    private final LongSupplier clock;
    private final SensitiveDataFilter sensitive;

    ExternalExcerpts(LongSupplier clock, SensitiveDataFilter sensitive) {
        this.clock = clock;
        this.sensitive = sensitive;
    }

    record Page(long actor, String selection, boolean automatic, long created, List<Excerpt> items, boolean partial) {}

    record Excerpt(String ref, String revision, String title, String content, boolean complete) {
        Map<String, Object> display(String selection, boolean preview) {
            String body = preview ? clip(content, 280) : content;
            return Map.of("source", "external", "blockRef", ref, "revision", revision,
                    "connectorId", selection, "title", title, preview ? "snippet" : "content", body,
                    "complete", complete && body.length() == content.length(), "readable", true);
        }
    }

    Page project(String key, long actor, String selection, boolean automatic, ConnectorFormat.Page response) {
        var items = new ArrayList<Excerpt>();
        for (int i = 0; i < Math.min(LIMIT, response.items().size()); i++) {
            var hit = response.items().get(i);
            String title = hit.title() == null ? "Untitled" : hit.title();
            if (!safe(title, 512) || !safe(hit.content(), 16_000)) continue;
            String content = clip(hit.content(), 2048);
            String ref = key + "." + i;
            items.add(new Excerpt(ref, revision(ref, selection, hit), clip(title, 120), content,
                    hit.complete() && content.length() == hit.content().length()));
        }
        boolean partial = response.truncated() || response.nextCursor() != null || items.size() < response.items().size();
        return new Page(actor, selection, automatic, clock.getAsLong(), List.copyOf(items), partial);
    }

    private boolean safe(String text, int limit) {
        if (text == null || text.length() > limit || text.isBlank()) return false;
        // Inspect the whole field before slicing. Never include a partial credential from outside the window.
        String normalized = Normalizer.normalize(text, Normalizer.Form.NFKC);
        return normalized.length() <= limit && !RESTRICTED.matcher(normalized).find()
                && !normalized.stripLeading().startsWith("[") && normalized.equals(sensitive.filter(normalized));
    }

    private static String clip(String value, int limit) {
        if (value.length() <= limit) return value;
        return value.substring(0, Character.isHighSurrogate(value.charAt(limit - 1)) ? limit - 1 : limit);
    }

    // The local revision identifies this excerpt, including responses without a stable remote ID.
    private static String revision(String ref, String selection, ConnectorFormat.Hit hit) {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            for (String part : new String[]{ref, selection, hit.id(), hit.revision(), hit.title(), hit.content()}) {
                if (part != null && part.length() <= 16_000) digest.update(part.getBytes(StandardCharsets.UTF_8));
                digest.update((byte) 0);
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    static String key(String ref) {
        if (ref == null || ref.length() > 64) return null;
        var parsed = REF.matcher(ref);
        return parsed.matches() ? parsed.group(1) : null;
    }

    synchronized void save(String key, Page page) {
        long now = clock.getAsLong();
        pages.values().removeIf(entry -> now - entry.created() >= TTL);
        int count = 0;
        String oldest = null;
        for (var entry : pages.entrySet()) {
            if (entry.getValue().actor() == page.actor()) {
                if (oldest == null) oldest = entry.getKey();
                count++;
            }
        }
        if (count >= PER_ACTOR) pages.remove(oldest);
        if (pages.size() >= MAX_PAGES) pages.remove(pages.keySet().iterator().next());
        pages.put(key, page);
    }

    synchronized Page get(String key, long actor, String selection) {
        var page = pages.get(key);
        if (page == null || page.actor() != actor) return null;
        if (selection == null ? !page.automatic() : !page.selection().equals(selection)) return null;
        if (clock.getAsLong() - page.created() < TTL) return page;
        pages.remove(key);
        return null;
    }

    synchronized void remove(String key) {
        pages.remove(key);
    }
}
