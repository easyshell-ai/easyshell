package com.easyshell.server.ai.knowledge;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.common.time.StorageTime;
import lombok.AccessLevel;
import lombok.Setter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Shared custom bases and a read-only system guide. Keyword search does not require embeddings.
 */
@Service
public class KnowledgeBaseService {

    private static final int MAX_NAME = 128;
    private static final int MAX_DESCRIPTION = 1000;
    private static final int MAX_TITLE = 255;
    private static final int MAX_WHEN = 1000;
    private static final int MAX_CONTENT = 2_000_000;
    private static final int MAX_IMPORT_BLOCKS = 200;
    public static final int MAX_QUERY_LENGTH = 256;
    private static final int MAX_QUERY_TOKENS = 8;
    private static final int SNIPPET_LENGTH = 994;
    private static final int SNIPPET_LEAD_IN = 120;
    private static final Pattern SEARCH_SEPARATOR = Pattern.compile("[\\s,，。.;；:：!?！？/\\\\|()（）\\[\\]{}]+");
    private static final Pattern MARKDOWN_HEADING = Pattern.compile("^ {0,3}##(?:[\\t ]+|$)(.*)$");
    private static final Pattern MARKDOWN_FENCE = Pattern.compile("^ {0,3}(`{3,}|~{3,})(.*)$");

    private final JdbcTemplate jdbc;
    private final NamedParameterJdbcTemplate namedJdbc;
    private final KnowledgeIndex index;

    public KnowledgeBaseService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
        this.namedJdbc = new NamedParameterJdbcTemplate(jdbc);
        this.index = new KnowledgeIndex(jdbc);
    }

    public record BaseView(String id, String scope, Long ownerUserId, String name, String description,
                           boolean enabled, boolean readonly, List<String> agentKeys, int entryCount,
                           long version, Instant createdAt, Instant updatedAt) { }

    public record EntryView(String id, String knowledgeBaseId, String title, String whenToUse,
                            String content, boolean enabled, int sortOrder, long version,
                            Instant createdAt, Instant updatedAt) { }

    public record EntryPage(List<EntryView> items, int page, int size, long total, int totalPages) { }

    public record BaseRequest(String name, String description, Boolean enabled, List<String> agentKeys) { }

    public record EntryRequest(String title, String whenToUse, String content, Boolean enabled,
                               Integer sortOrder) { }

    @Setter
    public static class BasePatch {
        private String name;
        private String description;
        @Setter(AccessLevel.NONE)
        private boolean descriptionPresent;
        private Boolean enabled;
        private Long expectedVersion;

        /** Accepted for older clients; the library is shared across Agents. */
        public void setAgentKeys(List<String> ignored) { }

        public void setDescription(String description) {
            this.description = description;
            this.descriptionPresent = true;
        }
    }

    @Setter
    public static class EntryPatch {
        private String title;
        private String whenToUse;
        @Setter(AccessLevel.NONE)
        private boolean whenToUsePresent;
        private String content;
        private Boolean enabled;
        private Integer sortOrder;
        private Long expectedVersion;

        public void setWhenToUse(String whenToUse) {
            this.whenToUse = whenToUse;
            this.whenToUsePresent = true;
        }
    }

    public record ImportRequest(String content, String delimiter, String whenToUse) { }

    public record ImportBlock(String title, String whenToUse, String content) { }

    public record DocumentRequest(String entryId, Long expectedVersion, String title, String whenToUse,
                                  String content, Boolean enabled, Integer sortOrder, String mode,
                                  Integer headingLevel, String delimiter, String previewDigest) { }

    public record DocumentView(EntryView entry, String mode, int headingLevel, String delimiter, Long operatedBy) { }

    public record PreviewBlock(int ordinal, String title, List<String> headingPath, List<Integer> lines,
                               String content, boolean complete) { }

    public record Changes(int added, int updated, int removed, int unchanged) { }

    public record DocumentPreview(String previewDigest, int blockCount, List<PreviewBlock> blocks, Changes changes) { }

    private record Draft(String title, String when, KnowledgeChunker.Rule rule, List<KnowledgeChunker.Block> blocks,
                         String digest) { }

    public record SearchHit(String knowledgeBaseId, String knowledgeBaseName, String entryId,
                            String title, String whenToUse, String snippet, int score) { }

    private record BaseRow(String id, String scope, Long ownerUserId, String name, String description,
                           boolean enabled, long version) { }

    public List<BaseView> listBases(Long userId) {
        requireUser(userId);
        return jdbc.query("""
                        SELECT b.id,b.scope,b.owner_user_id,b.name,b.description,b.enabled,b.version,
                               b.created_at,b.updated_at,
                               (SELECT COUNT(*) FROM ai_knowledge_entry e
                                WHERE e.knowledge_base_id=b.id) AS entry_count
                        FROM ai_knowledge_base b
                        ORDER BY CASE WHEN b.scope='SYSTEM' THEN 0 ELSE 1 END,
                                 b.updated_at DESC,b.id
                        """,
                (rs, row) -> baseView(rs));
    }

    public List<EntryView> listEntries(Long userId, String baseId) {
        return listEntriesPage(userId, baseId, 0, 2000).items();
    }

    public EntryView readEntry(Long userId, String baseId, String entryId) {
        requireUser(userId);
        requireBase(userId, baseId, false);
        return entry(baseId, entryId);
    }

    public EntryPage listEntriesPage(Long userId, String baseId, int page, int size) {
        return listEntriesPage(userId, baseId, page, size, null);
    }

    public EntryPage listEntriesPage(Long userId, String baseId, int page, int size, String query) {
        requireUser(userId);
        requireBase(userId, baseId, false);
        int safePage = Math.max(0, page);
        int safeSize = Math.max(1, Math.min(size <= 0 ? 50 : size, 200));
        String filter = normalizeQuery(query);
        var args = new MapSqlParameterSource("baseId", baseId);
        String from = " FROM ai_knowledge_entry WHERE knowledge_base_id=:baseId";
        if (!filter.isEmpty()) {
            from += " AND (" + matchPosition("title", "query") + " > 0 OR "
                    + matchPosition("when_to_use", "query") + " > 0 OR "
                    + matchPosition("content", "query") + " > 0)";
            args.addValue("query", filter);
        }
        Long total = namedJdbc.queryForObject("SELECT COUNT(*)" + from, args, Long.class);
        long count = total == null ? 0L : total;
        args.addValue("size", safeSize).addValue("offset", (long) safePage * safeSize);
        List<EntryView> items = namedJdbc.query("""
                        SELECT id,knowledge_base_id,title,when_to_use,content,enabled,sort_order,
                               version,created_at,updated_at
                        """ + from + " ORDER BY sort_order,id LIMIT :size OFFSET :offset",
                args, (rs, row) -> entryView(rs));
        int pages = count == 0 ? 0 : (int) ((count + safeSize - 1) / safeSize);
        return new EntryPage(items, safePage, safeSize, count, pages);
    }

    @Transactional
    public BaseView createBase(Long userId, BaseRequest request) {
        requireUser(userId);
        String name = requiredName(request == null ? null : request.name());
        String description = bounded(request == null ? null : request.description(), MAX_DESCRIPTION);
        String id = "kb_" + UUID.randomUUID().toString().replace("-", "").substring(0, 20);
        jdbc.update("""
                        INSERT INTO ai_knowledge_base(id,scope,owner_user_id,name,description,enabled,version,
                                                      created_at,updated_at)
                        VALUES(?,'SHARED',?,?,?,?,0,CURRENT_TIMESTAMP(6),CURRENT_TIMESTAMP(6))
                        """,
                id, userId, name, description, request == null || !Boolean.FALSE.equals(request.enabled()));
        return base(userId, id);
    }

    @Transactional
    public BaseView updateBase(Long userId, String baseId, BasePatch patch) {
        requireUser(userId);
        BaseRow current = requireBase(userId, baseId, true);
        checkVersion(patch.expectedVersion, current.version(), "KNOWLEDGE_BASE_VERSION_CONFLICT");
        String name = patch.name == null ? current.name() : requiredName(patch.name);
        String description = patch.descriptionPresent ? bounded(patch.description, MAX_DESCRIPTION)
                : current.description();
        boolean enabled = patch.enabled == null ? current.enabled() : patch.enabled;
        if (patch.name == null && !patch.descriptionPresent && patch.enabled == null) {
            return base(userId, baseId);
        }
        int updated = jdbc.update("""
                        UPDATE ai_knowledge_base
                        SET name=?,description=?,enabled=?,version=version+1,updated_at=CURRENT_TIMESTAMP(6)
                        WHERE id=? AND scope<>'SYSTEM'
                        """,
                name, description, enabled, baseId);
        if (updated != 1) throw BusinessException.coded(404, "KNOWLEDGE_BASE_NOT_FOUND");
        return base(userId, baseId);
    }

    @Transactional
    public void deleteBase(Long userId, String baseId) {
        requireUser(userId);
        requireBase(userId, baseId, true);
        jdbc.update("DELETE FROM ai_knowledge_base WHERE id=? AND scope<>'SYSTEM'", baseId);
    }

    @Transactional
    public EntryView createEntry(Long userId, String baseId, EntryRequest request) {
        requireUser(userId);
        requireBase(userId, baseId, true);
        String title = requiredTitle(request == null ? null : request.title());
        String when = bounded(request == null ? null : request.whenToUse(), MAX_WHEN);
        String content = requiredContent(request == null ? null : request.content());
        int sortOrder = request != null && request.sortOrder() != null
                ? Math.max(0, request.sortOrder()) : nextSortOrder(baseId, 1);
        EntryView entry = insertEntry(baseId, title, when, content, !Boolean.FALSE.equals(request.enabled()), sortOrder);
        index.index(entry, userId, KnowledgeChunker.DEFAULT);
        touchBase(baseId);
        return entry;
    }

    private EntryView insertEntry(String baseId, String title, String when, String content, boolean enabled, int sortOrder) {
        String id = "kbe_" + UUID.randomUUID().toString().replace("-", "").substring(0, 20);
        jdbc.update("""
                        INSERT INTO ai_knowledge_entry(id,knowledge_base_id,title,when_to_use,content,
                                                       enabled,sort_order,version,created_at,updated_at)
                        VALUES(?,?,?,?,?,?,?,0,CURRENT_TIMESTAMP(6),CURRENT_TIMESTAMP(6))
                        """,
                id, baseId, title, when, content, enabled, sortOrder);
        return entry(baseId, id);
    }

    @Transactional
    public EntryView updateEntry(Long userId, String baseId, String entryId, EntryPatch patch) {
        requireUser(userId);
        requireBase(userId, baseId, true);
        EntryView current = entry(baseId, entryId, true);
        checkVersion(patch.expectedVersion, current.version(), "KNOWLEDGE_ENTRY_VERSION_CONFLICT");
        if (patch.title == null && !patch.whenToUsePresent && patch.content == null
                && patch.enabled == null && patch.sortOrder == null) {
            return current;
        }
        String title = patch.title == null ? current.title() : requiredTitle(patch.title);
        String when = patch.whenToUsePresent ? bounded(patch.whenToUse, MAX_WHEN) : current.whenToUse();
        String content = patch.content == null ? current.content() : requiredContent(patch.content);
        boolean enabled = patch.enabled == null ? current.enabled() : patch.enabled;
        int sortOrder = patch.sortOrder == null ? current.sortOrder() : Math.max(0, patch.sortOrder);
        var updated = replaceEntry(current, title, when, content, enabled, sortOrder);
        index.index(updated, userId, index.settings(entryId).rule());
        touchBase(baseId);
        return updated;
    }

    private EntryView replaceEntry(EntryView current, String title, String when, String content, boolean enabled,
                                   int sortOrder) {
        int updated = jdbc.update("""
                        UPDATE ai_knowledge_entry
                        SET title=?,when_to_use=?,content=?,enabled=?,sort_order=?,version=version+1,
                            updated_at=CURRENT_TIMESTAMP(6)
                        WHERE id=? AND knowledge_base_id=? AND version=?
                        """,
                title, when, content, enabled, sortOrder, current.id(), current.knowledgeBaseId(), current.version());
        if (updated != 1) throw BusinessException.coded(409, "KNOWLEDGE_ENTRY_VERSION_CONFLICT");
        return entry(current.knowledgeBaseId(), current.id());
    }

    @Transactional
    public void deleteEntry(Long userId, String baseId, String entryId) {
        requireUser(userId);
        requireBase(userId, baseId, true);
        jdbc.update("DELETE FROM ai_knowledge_entry WHERE id=? AND knowledge_base_id=?", entryId, baseId);
        touchBase(baseId);
    }

    @Transactional
    public List<EntryView> importEntries(Long userId, String baseId, ImportRequest request) {
        requireUser(userId);
        requireBase(userId, baseId, true);
        List<ImportBlock> blocks = parseImport(request);
        int sortOrder = nextSortOrder(baseId, blocks.size());
        List<EntryView> created = new ArrayList<>();
        for (ImportBlock block : blocks) {
            var entry = insertEntry(baseId, block.title(), block.whenToUse(), block.content(), true, sortOrder++);
            index.index(entry, userId, KnowledgeChunker.DEFAULT);
            created.add(entry);
        }
        touchBase(baseId);
        return created;
    }

    public List<ImportBlock> previewImport(Long userId, String baseId, ImportRequest request) {
        requireUser(userId);
        requireBase(userId, baseId, true, false);
        return parseImport(request);
    }

    @Transactional(readOnly = true)
    public DocumentView readDocument(Long actor, String baseId, String entryId) {
        var entry = readEntry(actor, baseId, entryId);
        var settings = index.settings(entryId);
        var rule = settings.rule();
        return new DocumentView(entry, rule.mode(), rule.headingLevel(), rule.delimiter(), settings.operatedBy());
    }

    @Transactional(readOnly = true)
    public DocumentPreview previewDocument(Long actor, String baseId, DocumentRequest request) {
        requireUser(actor);
        requireBase(actor, baseId, true, false);
        EntryView current = currentDocument(baseId, request, false);
        var draft = draft(baseId, request);
        var blocks = draft.blocks().stream().map(block -> {
            int end = KnowledgeChunker.windowEnd(block.content(), 0);
            return new PreviewBlock(block.ordinal(), block.title(), block.headingPath(),
                    List.of(block.firstLine(), block.lastLine()), block.content().substring(0, end),
                    end == block.content().length());
        }).toList();
        return new DocumentPreview(draft.digest(), blocks.size(), blocks, changes(current, draft.blocks()));
    }

    @Transactional
    public EntryView saveDocument(Long actor, String baseId, DocumentRequest request) {
        requireUser(actor);
        var draft = draft(baseId, request);
        if (!draft.digest().equals(request.previewDigest())) {
            throw BusinessException.coded(409, "KNOWLEDGE_PREVIEW_CHANGED");
        }
        requireBase(actor, baseId, true);
        EntryView current = currentDocument(baseId, request, true);
        boolean enabled = request.enabled() == null ? current == null || current.enabled() : request.enabled();
        int sort = request.sortOrder() == null ? (current == null ? nextSortOrder(baseId, 1) : current.sortOrder())
                : Math.max(request.sortOrder(), 0);
        EntryView saved = current == null
                ? insertEntry(baseId, draft.title(), draft.when(), request.content(), enabled, sort)
                : replaceEntry(current, draft.title(), draft.when(), request.content(), enabled, sort);
        index.replace(saved.id(), saved.version(), actor, draft.rule(), draft.blocks(), null);
        touchBase(baseId);
        return saved;
    }

    private EntryView currentDocument(String baseId, DocumentRequest request, boolean lock) {
        if (request.entryId() == null && request.expectedVersion() == null) return null;
        if (request.entryId() == null || request.expectedVersion() == null) {
            throw BusinessException.coded(400, "KNOWLEDGE_INVALID_VERSION");
        }
        var current = entry(baseId, request.entryId(), lock);
        checkVersion(request.expectedVersion(), current.version(), "KNOWLEDGE_ENTRY_VERSION_CONFLICT");
        return current;
    }

    private static Draft draft(String baseId, DocumentRequest request) {
        String title = requiredTitle(request.title());
        String when = bounded(request.whenToUse(), MAX_WHEN);
        var rule = new KnowledgeChunker.Rule(request.mode(), request.headingLevel() == null ? 2 : request.headingLevel(),
                request.delimiter());
        var blocks = KnowledgeChunker.split(title, request.content(), rule);
        String digest = KnowledgeChunker.digest(baseId, request.entryId(), request.expectedVersion(), title, when,
                request.content(), request.enabled(), request.sortOrder(), rule.hash());
        return new Draft(title, when, rule, blocks, digest);
    }

    private Changes changes(EntryView current, List<KnowledgeChunker.Block> next) {
        if (current == null) return new Changes(next.size(), 0, 0, 0);
        var old = KnowledgeChunker.compatible(current.title(), current.content(), index.settings(current.id()).rule());
        var counts = new HashMap<String, Integer>();
        var headings = new HashMap<List<String>, Integer>();
        for (var block : old) {
            counts.merge(block.hash(), 1, Integer::sum);
            headings.merge(block.headingPath(), 1, Integer::sum);
        }
        int unchanged = 0;
        int retained = 0;
        for (var block : next) {
            if (counts.merge(block.hash(), -1, Integer::sum) >= 0) unchanged++;
            if (headings.merge(block.headingPath(), -1, Integer::sum) >= 0) retained++;
        }
        return new Changes(next.size() - retained, retained - unchanged, old.size() - retained, unchanged);
    }

    private static List<ImportBlock> parseImport(ImportRequest request) {
        String content = request == null ? null : request.content();
        if (content == null || content.isBlank()) {
            throw BusinessException.coded(400, "KNOWLEDGE_ENTRY_CONTENT_REQUIRED");
        }
        if (content.length() > MAX_CONTENT) {
            throw BusinessException.coded(400, "KNOWLEDGE_ENTRY_CONTENT_TOO_LONG");
        }
        String delimiter = request == null ? null : request.delimiter();
        if (delimiter == null || delimiter.isBlank()) delimiter = "##";
        delimiter = delimiter.strip();
        if (delimiter.length() > 32) throw BusinessException.coded(400, "DELIMITER_TOO_LONG");
        String when = bounded(request == null ? null : request.whenToUse(), MAX_WHEN);
        List<ImportBlock> blocks = new ArrayList<>();
        if (delimiter.equals("##")) {
            parseMarkdownBlocks(content, when, blocks);
        } else {
            // Custom delimiters are literal, including within a line or a code fence.
            int start = 0;
            for (int end = content.indexOf(delimiter); end >= 0; end = content.indexOf(delimiter, start)) {
                addImportBlock(blocks, null, content.substring(start, end), when, true);
                start = end + delimiter.length();
            }
            addImportBlock(blocks, null, content.substring(start), when, true);
        }
        if (blocks.isEmpty()) throw BusinessException.coded(400, "NO_KNOWLEDGE_BLOCKS");
        return List.copyOf(blocks);
    }

    private static void parseMarkdownBlocks(String content, String when, List<ImportBlock> blocks) {
        String heading = null;
        StringBuilder body = new StringBuilder();
        String fence = null;
        for (String line : (Iterable<String>) content.lines()::iterator) {
            var marker = MARKDOWN_FENCE.matcher(line);
            if (marker.matches()) {
                String run = marker.group(1);
                String rest = marker.group(2);
                if (fence == null && (run.charAt(0) == '~' || !rest.contains("`"))) {
                    fence = run;
                } else if (fence != null && run.startsWith(fence) && rest.isBlank()) {
                    fence = null;
                }
                body.append(line).append('\n');
                continue;
            }
            var nextHeading = MARKDOWN_HEADING.matcher(line);
            if (fence == null && nextHeading.matches()) {
                addImportBlock(blocks, heading, body.toString(), when, false);
                heading = headingTitle(nextHeading.group(1));
                body.setLength(0);
            } else {
                body.append(line).append('\n');
            }
        }
        addImportBlock(blocks, heading, body.toString(), when, false);
    }

    static String headingTitle(String text) {
        String heading = text.strip();
        int end = heading.length();
        while (end > 0 && heading.charAt(end - 1) == '#') end--;
        if (end == 0 || (end < heading.length() && Character.isWhitespace(heading.charAt(end - 1)))) {
            return heading.substring(0, end).stripTrailing();
        }
        return heading;
    }

    private static void addImportBlock(List<ImportBlock> blocks, String heading, String raw, String when,
                                       boolean customDelimiter) {
        if (heading == null && raw.isBlank()) return;
        if (blocks.size() >= MAX_IMPORT_BLOCKS) throw BusinessException.coded(400, "TOO_MANY_IMPORT_BLOCKS");
        String body = customDelimiter ? raw.strip() : trimBlankLines(raw);
        String title = heading;
        if (title == null) {
            String[] lines = body.split("\\R", 2);
            title = lines[0].strip().replaceFirst("^#+\\s*", "");
            if (lines.length > 1) {
                if (customDelimiter) {
                    body = lines[1].strip();
                } else if (lines[0].matches("^ {0,3}#{1,6}(?:[\\t ]+|$).*")) {
                    body = trimBlankLines(lines[1]);
                }
            }
        }
        if (title.isBlank()) title = "Imported block " + (blocks.size() + 1);
        if (title.length() > MAX_TITLE) title = title.substring(0, MAX_TITLE);
        if (body.isBlank()) body = heading == null || heading.isBlank() ? title : heading;
        blocks.add(new ImportBlock(title, when, body));
    }

    /** Default Markdown parsing normalizes newlines; preserve indentation and trailing hard breaks. */
    private static String trimBlankLines(String text) {
        int start = 0;
        while (start < text.length()) {
            int newline = text.indexOf('\n', start);
            if (newline < 0 || !text.substring(start, newline).isBlank()) break;
            start = newline + 1;
        }
        int end = text.length();
        while (end > start && text.charAt(end - 1) == '\n') {
            end--;
            int previous = text.lastIndexOf('\n', end - 1) + 1;
            if (previous < start || !text.substring(previous, end).isBlank()) break;
            end = previous;
        }
        return text.substring(start, end);
    }

    /**
     * Keyword search over the enabled shared library, regardless of Agent profile.
     */
    public List<SearchHit> search(Long userId, String agentKey, String query,
                                  String knowledgeBaseId, int requestedLimit) {
        requireUser(userId);
        String normalized = normalizeQuery(query);
        if (normalized.isEmpty()) return List.of();
        int limit = Math.max(1, Math.min(requestedLimit <= 0 ? 5 : requestedLimit, 10));
        var args = new MapSqlParameterSource()
                .addValue("limit", limit)
                .addValue("snippetLength", SNIPPET_LENGTH)
                .addValue("snippetLeadIn", SNIPPET_LEAD_IN);
        String baseFilter = "";
        if (knowledgeBaseId != null && !knowledgeBaseId.isBlank()) {
            baseFilter = " AND b.id=:baseId";
            args.addValue("baseId", knowledgeBaseId);
        }

        // Rank in the database, then extract an excerpt from only the winning rows.
        ScoreQuery terms = scoreQuery(normalized, args);
        String sql = """
                SELECT e.knowledge_base_id,b.name AS base_name,e.id,e.title,e.when_to_use,h.relevance,
                       CONCAT(CASE WHEN h.snippet_start > 1 THEN '...' ELSE '' END,
                              SUBSTRING(e.content, h.snippet_start, :snippetLength),
                              CASE WHEN CHAR_LENGTH(e.content) >= h.snippet_start + :snippetLength
                                   THEN '...' ELSE '' END) AS snippet
                FROM (
                    SELECT ranked.id,ranked.relevance,ranked.updated_at,
                           GREATEST(1, ranked.content_match - :snippetLeadIn) AS snippet_start
                    FROM (
                        SELECT e.id,e.updated_at,%s AS relevance,%s AS content_match
                        FROM ai_knowledge_entry e JOIN ai_knowledge_base b ON b.id=e.knowledge_base_id
                        WHERE e.enabled=1 AND b.enabled=1%s
                    ) ranked
                    WHERE ranked.relevance > 0
                    ORDER BY ranked.relevance DESC,ranked.updated_at DESC,ranked.id
                    LIMIT :limit
                ) h JOIN ai_knowledge_entry e ON e.id=h.id
                    JOIN ai_knowledge_base b ON b.id=e.knowledge_base_id
                ORDER BY h.relevance DESC,h.updated_at DESC,h.id
                """.formatted(terms.score(), terms.contentMatch(), baseFilter);
        return namedJdbc.query(sql, args, (rs, row) -> new SearchHit(rs.getString("knowledge_base_id"),
                rs.getString("base_name"), rs.getString("id"), rs.getString("title"),
                rs.getString("when_to_use"), rs.getString("snippet"), rs.getInt("relevance")));
    }

    public void requireEnabledBase(Long userId, String baseId) {
        requireUser(userId);
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM ai_knowledge_base "
                + "WHERE id=? AND enabled=TRUE", Integer.class, baseId);
        if (count == null || count != 1) throw BusinessException.coded(404, "KNOWLEDGE_BASE_NOT_FOUND");
    }

    private static String normalizeQuery(String query) {
        String normalized = query == null ? "" : query.strip().toLowerCase(Locale.ROOT);
        if (normalized.length() > MAX_QUERY_LENGTH) throw BusinessException.coded(400, "KNOWLEDGE_QUERY_TOO_LONG");
        return normalized;
    }

    private record ScoreQuery(String score, String contentMatch) { }

    private static ScoreQuery scoreQuery(String query, MapSqlParameterSource args) {
        Set<String> tokens = new LinkedHashSet<>();
        tokens.add(query);
        for (String token : SEARCH_SEPARATOR.split(query)) {
            if (tokens.size() >= MAX_QUERY_TOKENS) break;
            if (token.length() >= 2) tokens.add(token);
        }
        List<String> scores = new ArrayList<>();
        List<String> positions = new ArrayList<>();
        int index = 0;
        for (String term : tokens) {
            String param = "term" + index;
            args.addValue(param, term);
            int weight = index == 0 ? 2 : 1;
            scores.add(matchScore("e.title", param, 6 * weight));
            scores.add(matchScore("e.when_to_use", param, 3 * weight));
            scores.add(matchScore("e.content", param, weight));
            positions.add("NULLIF(" + matchPosition("e.content", param) + ",0)");
            index++;
        }
        positions.add("1");
        return new ScoreQuery(String.join(" + ", scores), "COALESCE(" + String.join(",", positions) + ")");
    }

    private static String matchScore(String column, String param, int weight) {
        return "CASE WHEN " + matchPosition(column, param) + " > 0 THEN " + weight + " ELSE 0 END";
    }

    private static String matchPosition(String column, String param) {
        return "LOCATE(:" + param + ", LOWER(" + column + "))";
    }

    private BaseView base(Long userId, String baseId) {
        BaseRow row = requireBase(userId, baseId, false);
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM ai_knowledge_entry "
                + "WHERE knowledge_base_id=?", Integer.class, baseId);
        return new BaseView(row.id(), row.scope(), row.ownerUserId(), row.name(), row.description(),
                row.enabled(), "SYSTEM".equals(row.scope()), List.of(), count == null ? 0 : count,
                row.version(), timestamp(baseId, "created_at"), timestamp(baseId, "updated_at"));
    }

    private BaseRow requireBase(Long userId, String baseId, boolean write) {
        return requireBase(userId, baseId, write, write);
    }

    private BaseRow requireBase(Long userId, String baseId, boolean write, boolean lock) {
        if (baseId == null || baseId.isBlank()) throw BusinessException.coded(404, "KNOWLEDGE_BASE_NOT_FOUND");
        List<BaseRow> rows = jdbc.query("SELECT id,scope,owner_user_id,name,description,enabled,version "
                        + "FROM ai_knowledge_base WHERE id=?" + (lock ? " FOR UPDATE" : ""),
                (rs, row) -> baseRow(rs), baseId);
        if (rows.isEmpty()) throw BusinessException.coded(404, "KNOWLEDGE_BASE_NOT_FOUND");
        BaseRow row = rows.get(0);
        if ("SYSTEM".equals(row.scope())) {
            if (write) throw BusinessException.coded(403, "SYSTEM_KNOWLEDGE_READ_ONLY");
            return row;
        }
        return row;
    }

    private int nextSortOrder(String baseId, int count) {
        Integer max = jdbc.queryForObject("SELECT MAX(sort_order) FROM ai_knowledge_entry WHERE knowledge_base_id=?",
                Integer.class, baseId);
        int last = max == null ? -1 : max;
        if ((long) last + count > Integer.MAX_VALUE) {
            throw BusinessException.coded(409, "KNOWLEDGE_SORT_ORDER_EXHAUSTED");
        }
        return last + 1;
    }

    private static void checkVersion(Long expected, long current, String conflict) {
        if (expected == null) return;
        if (expected < 0) throw BusinessException.coded(400, "KNOWLEDGE_INVALID_VERSION");
        if (expected != current) throw BusinessException.coded(409, conflict);
    }

    private void touchBase(String baseId) {
        jdbc.update("UPDATE ai_knowledge_base SET version=version+1,updated_at=CURRENT_TIMESTAMP(6) "
                + "WHERE id=?", baseId);
    }

    private EntryView entry(String baseId, String entryId) {
        return entry(baseId, entryId, false);
    }

    private EntryView entry(String baseId, String entryId, boolean lock) {
        return jdbc.query("SELECT id,knowledge_base_id,title,when_to_use,content,enabled,sort_order,"
                        + "version,created_at,updated_at FROM ai_knowledge_entry "
                        + "WHERE id=? AND knowledge_base_id=?" + (lock ? " FOR UPDATE" : ""),
                (rs, row) -> entryView(rs), entryId, baseId).stream().findFirst()
                .orElseThrow(() -> BusinessException.coded(404, "KNOWLEDGE_ENTRY_NOT_FOUND"));
    }

    private BaseView baseView(ResultSet rs) throws SQLException {
        String id = rs.getString("id");
        return new BaseView(id, rs.getString("scope"),
                rs.getObject("owner_user_id", Long.class), rs.getString("name"),
                rs.getString("description"), rs.getBoolean("enabled"),
                "SYSTEM".equals(rs.getString("scope")), List.of(),
                rs.getInt("entry_count"), rs.getLong("version"),
                instant(rs.getTimestamp("created_at")), instant(rs.getTimestamp("updated_at")));
    }

    private EntryView entryView(ResultSet rs) throws SQLException {
        return new EntryView(rs.getString("id"), rs.getString("knowledge_base_id"),
                rs.getString("title"), rs.getString("when_to_use"), rs.getString("content"),
                rs.getBoolean("enabled"), rs.getInt("sort_order"), rs.getLong("version"),
                instant(rs.getTimestamp("created_at")), instant(rs.getTimestamp("updated_at")));
    }

    private static BaseRow baseRow(ResultSet rs) throws SQLException {
        return new BaseRow(rs.getString("id"), rs.getString("scope"),
                rs.getObject("owner_user_id", Long.class), rs.getString("name"),
                rs.getString("description"), rs.getBoolean("enabled"), rs.getLong("version"));
    }

    private Instant timestamp(String baseId, String column) {
        try {
            return jdbc.query("SELECT " + column + " FROM ai_knowledge_base WHERE id=?",
                    rs -> rs.next() ? instant(rs.getTimestamp(1)) : null, baseId);
        } catch (RuntimeException unavailable) {
            return null;
        }
    }

    private static Instant instant(java.sql.Timestamp value) {
        if (value == null) return null;
        LocalDateTime local = value.toLocalDateTime();
        return StorageTime.instant(local);
    }

    private static void requireUser(Long userId) {
        if (userId == null || userId <= 0) throw new BusinessException(401, "User authentication required");
    }

    private static String requiredName(String value) {
        String text = value == null ? "" : value.strip();
        if (text.isBlank()) throw BusinessException.coded(400, "KNOWLEDGE_BASE_NAME_REQUIRED");
        if (text.length() > MAX_NAME) throw BusinessException.coded(400, "KNOWLEDGE_BASE_NAME_TOO_LONG");
        return text;
    }

    private static String requiredTitle(String value) {
        String text = value == null ? "" : value.strip();
        if (text.isBlank()) throw BusinessException.coded(400, "KNOWLEDGE_ENTRY_TITLE_REQUIRED");
        if (text.length() > MAX_TITLE) throw BusinessException.coded(400, "KNOWLEDGE_ENTRY_TITLE_TOO_LONG");
        return text;
    }

    private static String requiredContent(String value) {
        String text = value == null ? "" : value;
        if (text.isBlank()) throw BusinessException.coded(400, "KNOWLEDGE_ENTRY_CONTENT_REQUIRED");
        if (text.length() > MAX_CONTENT) throw BusinessException.coded(400, "KNOWLEDGE_ENTRY_CONTENT_TOO_LONG");
        return text;
    }

    private static String bounded(String value, int max) {
        if (value == null) return null;
        String text = value.strip();
        if (text.length() > max) throw BusinessException.coded(400, "KNOWLEDGE_FIELD_TOO_LONG");
        return text.isBlank() ? null : text;
    }
}
