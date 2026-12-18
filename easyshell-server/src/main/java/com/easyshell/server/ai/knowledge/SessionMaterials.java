package com.easyshell.server.ai.knowledge;

import com.easyshell.server.ai.security.AiSessionAccess;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.common.exception.BusinessException;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.concurrent.CancellationException;
import java.util.regex.Pattern;

/** Explicit lookup in one admitted conversation. Never registered for global knowledge searches. */
@Component
public class SessionMaterials {
    private static final Pattern REF = Pattern.compile(
            "project:(note|source):([A-Za-z0-9_-]{1,64}):([a-f0-9]{64}):([1-9][0-9]{0,3})");
    private static final Pattern CURSOR = Pattern.compile("([1-9][0-9]{0,4}):[a-f0-9]{64}");
    private static final Pattern RESTRICTED = Pattern.compile(
            "(?im)//|www\\.|\\]\\(|\\b(?:https?|file|ftp|data|mailto|javascript):|\\.[a-z]{2,16}/"
            + "|\\b(?:authorization|bearer|cookie|credential|private[ _-]?key|api[ _-]?key|access[ _-]?key"
            + "|password|passwd|secret|token|stdout|stderr|raw[ _-]?(?:log|output)|task[ _-]?log)\\b"
            + "|-----BEGIN|\\beyJ[\\w-]+\\.[\\w-]+\\.|(?:密码|密钥|令牌|口令)"
            + "|^\\h*(?:\\d{4}-\\d\\d-\\d\\d[T ]\\d\\d:\\d\\d|\\[?(?:TRACE|DEBUG|INFO|WARN|ERROR)\\b)");
    private static final String NOTES = """
            SELECT id,kind,title,body AS material,version,origin_session_id AS origin,NULL AS source_digest
            FROM ai_project_knowledge
            WHERE kind='NOTE' AND workspace_cluster_id=:cluster
              AND (:cluster<>0 OR origin_session_id=:session)
            """;
    // The external reference column is deliberately never selected, followed or resolved.
    private static final String SOURCES = """
            SELECT id,kind,title,content AS material,version,session_id AS origin,content_digest AS source_digest
            FROM ai_chat_source_context
            WHERE session_id=:session AND user_id=:actor AND kind IN ('NOTE','ISSUE','ALERT','DASHBOARD')
            """;

    private final NamedParameterJdbcTemplate jdbc;
    private final AiSessionAccess sessions;
    private final SensitiveDataFilter sensitive;

    public SessionMaterials(JdbcTemplate jdbc, AiSessionAccess sessions, SensitiveDataFilter sensitive) {
        this.jdbc = new NamedParameterJdbcTemplate(jdbc);
        this.sessions = sessions;
        this.sensitive = sensitive;
    }

    private record Scope(Long actor, String session, long cluster) {}
    private record Row(String id, String kind, String title, String text, long version, String origin, String checksum) {}
    private record Document(String prefix, String kind, String revision, List<KnowledgeChunker.Block> blocks) {
        String ref(int ordinal) {
            return prefix + ":" + revision + ":" + ordinal;
        }
    }
    private record Hit(Document doc, KnowledgeChunker.Block block, KnowledgeTerms.Match match) {}
    private static final Comparator<Hit> BEST = Comparator.comparingInt((Hit hit) -> hit.match().score())
            .reversed().thenComparing(hit -> hit.doc().prefix()).thenComparingInt(hit -> hit.block().ordinal());

    public Map<String, Object> search(Long actor, String sessionId, String query, int limit) {
        long start = System.nanoTime();
        Scope scope = scope(actor, sessionId);
        if (query == null || query.isBlank() || query.length() > KnowledgeBaseService.MAX_QUERY_LENGTH) {
            throw BusinessException.coded(400, "KNOWLEDGE_INVALID_QUERY");
        }
        int count = Math.min(10, limit <= 0 ? 5 : limit);
        var terms = new KnowledgeTerms(query);
        var best = new PriorityQueue<>(count + 1, BEST.reversed());
        boolean partial = false;
        int remaining = 1_000_000;
        for (boolean source : List.of(true, false)) {
            if (remaining < 0) break;
            var rows = rows(scope, source, null);
            if (rows.size() > 100) partial = true;
            for (var row : rows.subList(0, Math.min(rows.size(), 100))) {
                if (Thread.currentThread().isInterrupted()) throw new CancellationException();
                remaining -= row.text() == null ? 0 : row.text().length();
                if (remaining < 0) {
                    partial = true;
                    break;
                }
                Document doc = document(scope, row, source);
                if (doc == null) continue;
                for (var block : doc.blocks()) {
                    var match = terms.score(block.title(), row.title() + "\n" + block.document(), null,
                            KnowledgeTerms.normalize(block.content()));
                    if (match == null) continue;
                    best.add(new Hit(doc, block, match));
                    if (best.size() > count) best.poll();
                }
            }
        }
        var items = best.stream().sorted(BEST).map(hit -> {
            var block = hit.block();
            int offset = Math.max(0, Math.min(hit.match().position() - 250, block.content().length() - KnowledgeChunker.WINDOW));
            var item = window(hit.doc(), block, KnowledgeChunker.boundary(block.content(), offset));
            item.put("snippet", item.get("content"));
            item.put("matched", hit.match().matched());
            if (offset > 0) item.put("complete", false);
            return item;
        }).toList();
        String status = !items.isEmpty() ? "HIT" : partial ? "UNAVAILABLE" : "NO_MATCH";
        String coverage = partial ? "PARTIAL" : "COMPLETE";
        long elapsed = (System.nanoTime() - start) / 1_000_000;
        return Map.of("items", items, "status", status, "coverage", coverage, "elapsedMs", elapsed,
                "sources", List.of(Map.of("source", "project", "status", status, "coverage", coverage, "elapsedMs", elapsed)));
    }

    public Map<String, Object> read(Long actor, String sessionId, String ref, String direction, String cursor) {
        long start = System.nanoTime();
        Scope scope = scope(actor, sessionId);
        var parsed = REF.matcher(ref == null ? "" : ref);
        if (!parsed.matches()) return unavailable();
        boolean source = parsed.group(1).equals("source");
        var rows = rows(scope, source, parsed.group(2));
        if (rows.size() != 1) return unavailable();
        var doc = document(scope, rows.get(0), source);
        int ordinal = Integer.parseInt(parsed.group(4));
        if (doc == null || ordinal > doc.blocks().size() || !doc.ref(ordinal).equals(ref)) return unavailable();
        int target = switch (direction == null ? "CURRENT" : direction) {
            case "CURRENT" -> ordinal;
            case "PREVIOUS" -> ordinal - 1;
            case "NEXT" -> ordinal + 1;
            default -> 0;
        };
        if (target < 1 || target > doc.blocks().size()) return unavailable();
        var block = doc.blocks().get(target - 1);
        int offset = 0;
        if (cursor != null) {
            var page = CURSOR.matcher(cursor);
            if (target != ordinal || !page.matches()) return unavailable();
            offset = Integer.parseInt(page.group(1));
            if (offset >= block.content().length() || KnowledgeChunker.boundary(block.content(), offset) != offset
                    || !cursor.equals(cursor(ref, offset))) return unavailable();
        }
        var result = window(doc, block, offset);
        result.put("status", "HIT");
        result.put("coverage", "COMPLETE");
        result.put("elapsedMs", (System.nanoTime() - start) / 1_000_000);
        return result;
    }

    public boolean permitsReuse(Long actor, String sessionId, String ref) {
        try {
            return ref != null && ref.equals(read(actor, sessionId, ref, "CURRENT", null).get("blockRef"));
        } catch (BusinessException | DataAccessException unavailable) {
            return false;
        }
    }

    private Scope scope(Long actor, String sessionId) {
        if (actor == null || actor <= 0 || sessionId == null || sessionId.isBlank() || sessionId.length() > 64) {
            throw BusinessException.coded(403, "PROJECT_MATERIAL_UNAVAILABLE");
        }
        var session = sessions.requireReadable(sessionId, actor);
        if (!sessionId.equals(session.getId()) || session.getParentSessionId() != null || session.getArchivedAt() != null) {
            throw BusinessException.coded(403, "PROJECT_MATERIAL_UNAVAILABLE");
        }
        return new Scope(actor, sessionId, session.getWorkspaceClusterId() == null ? 0L : session.getWorkspaceClusterId());
    }

    private List<Row> rows(Scope scope, boolean source, String id) {
        String sql = (source ? SOURCES : NOTES) + (id == null ? " ORDER BY id LIMIT 101" : " AND id=:id");
        return jdbc.query(sql, Map.of("session", scope.session(), "actor", scope.actor(), "cluster", scope.cluster(),
                        "id", id == null ? "" : id), (rs, i) -> new Row(rs.getString("id"), rs.getString("kind"),
                        rs.getString("title"), rs.getString("material"), rs.getLong("version"),
                        rs.getString("origin"), rs.getString("source_digest")));
    }

    private Document document(Scope scope, Row row, boolean source) {
        if ((source || scope.cluster() == 0) && !scope.session().equals(row.origin())) return null;
        String text = row.text();
        if (!source && (text == null || text.isBlank())) text = row.title();
        if (text == null || text.isBlank() || text.length() > (source ? 50_000 : 20_000)
                || !row.id().matches("[a-zA-Z0-9_-]{1,64}") || !safe(row.title()) || !safe(text)) return null;
        if (source && !checksum(text).equals(row.checksum())) return null;
        String prefix = "project:" + (source ? "source:" : "note:") + row.id();
        String revision = KnowledgeChunker.digest(KnowledgeChunker.DEFAULT.hash(), scope.actor(), scope.session(),
                scope.cluster(), prefix, row.kind(), row.origin(), row.version(), row.title(), row.text());
        return new Document(prefix, source ? "SESSION_" + row.kind() : "PROJECT_NOTE", revision,
                KnowledgeChunker.compatible(row.title(), text, KnowledgeChunker.DEFAULT));
    }

    // Inspect the entire material before splitting; never return a partial key, URL or log from a neighboring window.
    private boolean safe(String text) {
        String normalized = KnowledgeTerms.normalize(text);
        return !sensitive.isSensitiveField(normalized) && !RESTRICTED.matcher(normalized).find()
                && text.equals(sensitive.filter(text));
    }

    private static String checksum(String text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static String cursor(String ref, int offset) {
        return offset + ":" + KnowledgeChunker.digest(ref, offset);
    }

    private static Map<String, Object> window(Document doc, KnowledgeChunker.Block block, int offset) {
        int end = KnowledgeChunker.windowEnd(block.content(), offset);
        boolean complete = end == block.content().length();
        String ref = doc.ref(block.ordinal());
        var item = new LinkedHashMap<String, Object>();
        item.put("blockRef", ref);
        item.put("source", "project");
        item.put("materialKind", doc.kind());
        item.put("revision", doc.revision());
        item.put("documentId", doc.prefix());
        item.put("ordinal", block.ordinal());
        item.put("title", block.title());
        item.put("headingPath", block.headingPath());
        item.put("lines", List.of(block.firstLine(), block.lastLine()));
        item.put("content", block.content().substring(offset, end));
        item.put("offset", offset);
        item.put("complete", complete);
        item.put("nextCursor", complete ? null : cursor(ref, end));
        item.put("hasNext", block.ordinal() < doc.blocks().size());
        item.put("hasPrevious", block.ordinal() > 1);
        item.put("readable", true);
        return item;
    }

    private static Map<String, Object> unavailable() {
        return Map.of("status", "UNAVAILABLE", "coverage", "UNAVAILABLE", "reason", "REFERENCE_UNAVAILABLE");
    }
}
