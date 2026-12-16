package com.easyshell.server.ai.knowledge;

import com.easyshell.server.common.exception.BusinessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.concurrent.CancellationException;
import java.util.regex.Pattern;

/** Rank enabled current blocks, then resolve the winners against the live documents in one batch. */
final class LocalKnowledge {
    static final String KIND = "local";
    private static final int MAX_BLOCKS = 30_000;
    private static final int MAX_CHARS = 32_000_000;
    private static final Pattern REFERENCE = Pattern.compile(
            "local:([a-zA-Z0-9_-]{1,64}):([0-9]{1,19}):([0-9a-f]{64}):([1-9][0-9]{0,4})");
    private static final String VISIBLE = """
            FROM ai_knowledge_entry e JOIN ai_knowledge_base b ON b.id=e.knowledge_base_id
            LEFT JOIN ai_knowledge_document d ON d.entry_id=e.id
            """;
    private static final String SCAN = """
            SELECT e.id,e.version,e.title,e.when_to_use,d.split_mode,d.heading_level,d.split_delimiter,d.parser_version,
                k.rule_hash,k.block_no,k.heading,k.document_heading,k.block_hash,
                CASE WHEN k.block_no IS NULL THEN e.content ELSE k.search_body END AS body
            """ + VISIBLE + """
            LEFT JOIN ai_knowledge_block k ON k.entry_id=e.id AND d.entry_version=e.version
                AND d.parser_version=? AND d.index_error IS NULL AND k.entry_version=e.version AND k.rule_hash=d.rule_hash
            WHERE e.enabled=1 AND b.enabled=1
            """;
    private static final String DOCUMENTS = """
            SELECT e.id,e.version,e.title,e.content,e.knowledge_base_id,b.name,b.scope,
                d.split_mode,d.heading_level,d.split_delimiter,d.parser_version
            """ + VISIBLE + " WHERE e.enabled=1 AND b.enabled=1 AND e.id IN (:ids)";

    private final JdbcTemplate jdbc;

    LocalKnowledge(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    record Results(List<Map<String, Object>> items, boolean partial) { }

    private record Candidate(String id, long version, String rule, int ordinal, String hash, KnowledgeTerms.Match match) { }

    private static final Comparator<Candidate> BEST_FIRST = Comparator
            .comparingInt((Candidate hit) -> hit.match().score()).reversed()
            .thenComparing(Candidate::id).thenComparingInt(Candidate::ordinal);

    private record Document(String id, long version, String rule, String fingerprint, String baseId, String name, String source,
                            List<KnowledgeChunker.Block> blocks) {
        String ref(int ordinal) {
            return KIND + ":" + id + ":" + version + ":" + fingerprint + ":" + ordinal;
        }
    }

    Results search(String query, String baseId, int limit) {
        if (baseId != null && jdbc.queryForList("SELECT id FROM ai_knowledge_base WHERE id=? AND enabled=1",
                String.class, baseId).isEmpty()) {
            throw new BusinessException(404, "KNOWLEDGE_BASE_NOT_FOUND");
        }
        var terms = new KnowledgeTerms(query);
        var ranked = new PriorityQueue<>(limit + 1, BEST_FIRST.reversed());
        String sql = SCAN + (baseId == null ? "" : " AND b.id=?") + " LIMIT " + (MAX_BLOCKS + 1);
        long start = System.nanoTime();
        boolean partial = Boolean.TRUE.equals(jdbc.query(connection -> {
            var ps = connection.prepareStatement(sql);
            if ("MySQL".equals(connection.getMetaData().getDatabaseProductName())) {
                ps.setFetchSize(Integer.MIN_VALUE);
            }
            ps.setQueryTimeout(3);
            ps.setInt(1, KnowledgeChunker.VERSION);
            if (baseId != null) ps.setString(2, baseId);
            return ps;
        }, rs -> {
            int blocks = 0;
            int chars = 0;
            boolean incomplete = false;
            while (rs.next()) {
                if (Thread.currentThread().isInterrupted()) throw new CancellationException();
                if (rs.getInt("parser_version") > KnowledgeChunker.VERSION) {
                    incomplete = true;
                    continue;
                }
                String body = rs.getString("body");
                chars += body.length();
                if (chars > MAX_CHARS || blocks >= MAX_BLOCKS || System.nanoTime() - start > 3_000_000_000L) {
                    return true;
                }
                String title = rs.getString("title");
                String when = rs.getString("when_to_use");
                if (rs.getString("rule_hash") != null) {
                    var match = terms.score(rs.getString("heading"), title + "\n" + rs.getString("document_heading"),
                            when, body);
                    if (match != null) offer(ranked, limit, rs, rs.getString("rule_hash"), rs.getInt("block_no"),
                            rs.getString("block_hash"), match);
                    blocks++;
                } else {
                    // During online backfill the only allowed fallback is the same visible revision.
                    try {
                        var rule = KnowledgeIndex.rule(rs);
                        for (var block : KnowledgeChunker.compatible(title, body, rule)) {
                            if (++blocks > MAX_BLOCKS) return true;
                            var match = terms.score(block.title(), title + "\n" + block.document(), when,
                                    KnowledgeTerms.normalize(block.content()));
                            if (match != null) offer(ranked, limit, rs, rule.hash(), block.ordinal(), block.hash(), match);
                        }
                    } catch (BusinessException invalid) {
                        incomplete = true;
                    }
                }
            }
            return incomplete;
        }));
        if (ranked.isEmpty()) return new Results(List.of(), partial);
        var documents = documents(ranked.stream().map(Candidate::id).distinct().toList(), baseId);
        List<Map<String, Object>> hits = new ArrayList<>();
        for (var hit : ranked.stream().sorted(BEST_FIRST).toList()) {
            var doc = documents.get(hit.id());
            if (doc == null || doc.version() != hit.version() || !doc.rule().equals(hit.rule())
                    || doc.blocks().size() < hit.ordinal()) {
                partial = true;
                continue;
            }
            var block = doc.blocks().get(hit.ordinal() - 1);
            if (!block.hash().equals(hit.hash())) {
                partial = true;
                continue;
            }
            String text = block.content();
            int offset = Math.max(0, Math.min(text.length() - KnowledgeChunker.WINDOW, hit.match().position() - 250));
            var item = window(doc, block, KnowledgeChunker.boundary(text, offset));
            item.put("matched", hit.match().matched());
            item.put("snippet", item.get("content"));
            if (offset != 0) item.put("complete", false);
            hits.add(item);
        }
        return new Results(hits, partial);
    }

    private static void offer(PriorityQueue<Candidate> ranked, int limit, ResultSet rs, String rule, int ordinal,
                              String hash, KnowledgeTerms.Match match) throws SQLException {
        ranked.offer(new Candidate(rs.getString("id"), rs.getLong("version"), rule, ordinal, hash, match));
        if (ranked.size() > limit) ranked.poll();
    }

    private Map<String, Document> documents(List<String> ids, String baseId) {
        String sql = DOCUMENTS + (baseId == null ? "" : " AND b.id=:baseId");
        var args = new HashMap<String, Object>();
        args.put("ids", ids);
        args.put("baseId", baseId);
        var result = new HashMap<String, Document>();
        new NamedParameterJdbcTemplate(jdbc).query(sql, args, rs -> {
            if (rs.getInt("parser_version") > KnowledgeChunker.VERSION) return;
            String id = rs.getString("id");
            var rule = KnowledgeIndex.rule(rs);
            String title = rs.getString("title");
            String text = rs.getString("content");
            var blocks = KnowledgeChunker.compatible(title, text, rule);
            String base = rs.getString("knowledge_base_id");
            String fingerprint = KnowledgeChunker.digest(base, rule.hash(), title, text);
            result.put(id, new Document(id, rs.getLong("version"), rule.hash(), fingerprint, base,
                    rs.getString("name"), "SYSTEM".equals(rs.getString("scope")) ? "SYSTEM" : "LOCAL", blocks));
        });
        return result;
    }

    Map<String, Object> read(String ref, String baseId, String direction, String cursor) {
        var parsed = REFERENCE.matcher(ref);
        if (!parsed.matches()) throw new BusinessException(400, "KNOWLEDGE_INVALID_BLOCK");
        String id = parsed.group(1);
        int ordinal = Integer.parseInt(parsed.group(4));
        var doc = documents(List.of(id), baseId).get(id);
        if (doc == null) throw new BusinessException(404, "KNOWLEDGE_BLOCK_NOT_FOUND");
        if (!doc.ref(ordinal).equals(ref) || ordinal > doc.blocks().size()) {
            return Map.of("status", "UNAVAILABLE", "coverage", "UNAVAILABLE", "reason", "VERSION_UNAVAILABLE",
                    "baseId", doc.baseId(), "documentId", doc.id(), "latestRevision", Long.toString(doc.version()));
        }
        int target = switch (direction) {
            case "NEXT" -> ordinal + 1;
            case "PREVIOUS" -> ordinal - 1;
            default -> ordinal;
        };
        if (target < 1 || target > doc.blocks().size()) {
            throw new BusinessException(404, "KNOWLEDGE_NO_NEIGHBOR");
        }
        var block = doc.blocks().get(target - 1);
        int offset = 0;
        if (cursor != null) {
            if (!cursor.matches("[1-9][0-9]{0,6}:[a-f0-9]{64}")) throw invalidCursor();
            offset = Integer.parseInt(cursor.substring(0, cursor.indexOf(':')));
            if (!cursor.equals(cursor(ref, offset)) || offset >= block.content().length()
                    || KnowledgeChunker.boundary(block.content(), offset) != offset) throw invalidCursor();
        }
        return window(doc, block, offset);
    }

    private static BusinessException invalidCursor() {
        return new BusinessException(400, "KNOWLEDGE_INVALID_CURSOR");
    }

    private static String cursor(String ref, int offset) {
        return offset + ":" + KnowledgeChunker.digest(ref, offset);
    }

    private static Map<String, Object> window(Document doc, KnowledgeChunker.Block block, int offset) {
        String ref = doc.ref(block.ordinal());
        int end = KnowledgeChunker.windowEnd(block.content(), offset);
        boolean finished = end == block.content().length();
        var result = new LinkedHashMap<String, Object>();
        result.put("source", doc.source());
        result.put("baseId", doc.baseId());
        result.put("baseName", doc.name());
        result.put("documentId", doc.id());
        result.put("revision", Long.toString(doc.version()));
        result.put("blockRef", ref);
        result.put("ordinal", block.ordinal());
        result.put("title", block.title());
        result.put("headingPath", block.headingPath());
        result.put("lines", List.of(block.firstLine(), block.lastLine()));
        result.put("content", block.content().substring(offset, end));
        result.put("offset", offset);
        result.put("fragment", offset > 0 || !finished);
        result.put("complete", finished);
        result.put("nextCursor", finished ? null : cursor(ref, end));
        result.put("hasPrevious", block.ordinal() > 1);
        result.put("hasNext", block.ordinal() < doc.blocks().size());
        result.put("readable", true);
        return result;
    }
}
