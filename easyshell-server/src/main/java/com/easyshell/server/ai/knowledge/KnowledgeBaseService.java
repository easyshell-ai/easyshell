package com.easyshell.server.ai.knowledge;

import com.easyshell.server.ai.agent.AgentDefinitionCatalog;
import com.easyshell.server.common.exception.BusinessException;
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
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Shared custom bases, legacy owner-scoped bases, and a read-only system guide.
 *
 * <p>System bases are seeded in English and always visible. User bases are visible only to
 * their owner; an optional Agent allow-list narrows which Agent profiles may retrieve them.
 * Keyword search works without an embedding provider.</p>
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

    public KnowledgeBaseService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
        this.namedJdbc = new NamedParameterJdbcTemplate(jdbc);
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
        private List<String> agentKeys;
        private Long expectedVersion;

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
                        WHERE b.scope IN ('SYSTEM','SHARED') OR (b.scope='USER' AND b.owner_user_id=?)
                        ORDER BY CASE WHEN b.scope='SYSTEM' THEN 0 ELSE 1 END,
                                 b.updated_at DESC,b.id
                        """,
                (rs, row) -> baseView(rs), userId);
    }

    public List<EntryView> listEntries(Long userId, String baseId) {
        return listEntriesPage(userId, baseId, 0, 2000).items();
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
        replaceAgentKeys(id, request == null ? null : request.agentKeys());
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
        if (patch.name == null && !patch.descriptionPresent && patch.enabled == null && patch.agentKeys == null) {
            return base(userId, baseId);
        }
        int updated = jdbc.update("""
                        UPDATE ai_knowledge_base
                        SET name=?,description=?,enabled=?,version=version+1,updated_at=CURRENT_TIMESTAMP(6)
                        WHERE id=? AND (scope='SHARED' OR (scope='USER' AND owner_user_id=?))
                        """,
                name, description, enabled, baseId, userId);
        if (updated != 1) throw new BusinessException(404, "KNOWLEDGE_BASE_NOT_FOUND");
        if (patch.agentKeys != null) replaceAgentKeys(baseId, patch.agentKeys);
        return base(userId, baseId);
    }

    @Transactional
    public void deleteBase(Long userId, String baseId) {
        requireUser(userId);
        requireBase(userId, baseId, true);
        jdbc.update("DELETE FROM ai_knowledge_base WHERE id=? AND (scope='SHARED' OR (scope='USER' AND owner_user_id=?))",
                baseId, userId);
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
        String id = "kbe_" + UUID.randomUUID().toString().replace("-", "").substring(0, 20);
        jdbc.update("""
                        INSERT INTO ai_knowledge_entry(id,knowledge_base_id,title,when_to_use,content,
                                                       enabled,sort_order,version,created_at,updated_at)
                        VALUES(?,?,?,?,?,?,?,0,CURRENT_TIMESTAMP(6),CURRENT_TIMESTAMP(6))
                        """,
                id, baseId, title, when, content,
                request == null || !Boolean.FALSE.equals(request.enabled()), sortOrder);
        touchBase(baseId);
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
        int updated = jdbc.update("""
                        UPDATE ai_knowledge_entry
                        SET title=?,when_to_use=?,content=?,enabled=?,sort_order=?,version=version+1,
                            updated_at=CURRENT_TIMESTAMP(6)
                        WHERE id=? AND knowledge_base_id=?
                        """,
                title, when, content, enabled, sortOrder, entryId, baseId);
        if (updated != 1) throw new BusinessException(404, "KNOWLEDGE_ENTRY_NOT_FOUND");
        touchBase(baseId);
        return entry(baseId, entryId);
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
            String id = "kbe_" + UUID.randomUUID().toString().replace("-", "").substring(0, 20);
            jdbc.update("""
                            INSERT INTO ai_knowledge_entry(id,knowledge_base_id,title,when_to_use,content,
                                                           enabled,sort_order,version,created_at,updated_at)
                            VALUES(?,?,?,?,?,1,?,0,CURRENT_TIMESTAMP(6),CURRENT_TIMESTAMP(6))
                            """,
                    id, baseId, block.title(), block.whenToUse(), block.content(), sortOrder++);
            created.add(entry(baseId, id));
        }
        touchBase(baseId);
        return created;
    }

    public List<ImportBlock> previewImport(Long userId, String baseId, ImportRequest request) {
        requireUser(userId);
        requireBase(userId, baseId, true, false);
        return parseImport(request);
    }

    private static List<ImportBlock> parseImport(ImportRequest request) {
        String content = request == null ? null : request.content();
        if (content == null || content.isBlank()) {
            throw new BusinessException(400, "KNOWLEDGE_ENTRY_CONTENT_REQUIRED");
        }
        if (content.length() > MAX_CONTENT) {
            throw new BusinessException(400, "KNOWLEDGE_ENTRY_CONTENT_TOO_LONG");
        }
        String delimiter = request == null ? null : request.delimiter();
        if (delimiter == null || delimiter.isBlank()) delimiter = "##";
        delimiter = delimiter.strip();
        if (delimiter.length() > 32) throw new BusinessException(400, "DELIMITER_TOO_LONG");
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
        if (blocks.isEmpty()) throw new BusinessException(400, "NO_KNOWLEDGE_BLOCKS");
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

    private static String headingTitle(String text) {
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
        if (blocks.size() >= MAX_IMPORT_BLOCKS) throw new BusinessException(400, "TOO_MANY_IMPORT_BLOCKS");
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
     * Keyword search used by the AI tool. System, shared and actor-owned bases are eligible;
     * a base with no Agent rows is available to all Agents, otherwise only to listed keys.
     */
    public List<SearchHit> search(Long userId, String agentKey, String query,
                                  String knowledgeBaseId, int requestedLimit) {
        requireUser(userId);
        String normalized = normalizeQuery(query);
        if (normalized.isEmpty()) return List.of();
        int limit = Math.max(1, Math.min(requestedLimit <= 0 ? 5 : requestedLimit, 10));
        String key = agentKey == null ? "" : agentKey.strip();
        var args = new MapSqlParameterSource("userId", userId)
                .addValue("agentKey", AgentDefinitionCatalog.KEYS.contains(key) ? key : "")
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
                        WHERE e.enabled=1 AND b.enabled=1
                          AND (b.scope IN ('SYSTEM','SHARED') OR (b.scope='USER' AND b.owner_user_id=:userId))
                          AND (NOT EXISTS (SELECT 1 FROM ai_knowledge_base_agent a
                                           WHERE a.knowledge_base_id=b.id)
                               OR (:agentKey <> '' AND EXISTS (SELECT 1 FROM ai_knowledge_base_agent a
                                          WHERE a.knowledge_base_id=b.id AND a.agent_key=:agentKey)))%s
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

    /** Agent keys allowed to see a base; an empty list means all Agents. */
    public List<String> agentKeys(String baseId) {
        return jdbc.query("SELECT agent_key FROM ai_knowledge_base_agent "
                        + "WHERE knowledge_base_id=? ORDER BY agent_key",
                (rs, row) -> rs.getString(1), baseId);
    }

    private static String normalizeQuery(String query) {
        String normalized = query == null ? "" : query.strip().toLowerCase(Locale.ROOT);
        if (normalized.length() > MAX_QUERY_LENGTH) throw new BusinessException(400, "KNOWLEDGE_QUERY_TOO_LONG");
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
                row.enabled(), "SYSTEM".equals(row.scope()), agentKeys(baseId), count == null ? 0 : count,
                row.version(), timestamp(baseId, "created_at"), timestamp(baseId, "updated_at"));
    }

    private BaseRow requireBase(Long userId, String baseId, boolean write) {
        return requireBase(userId, baseId, write, write);
    }

    private BaseRow requireBase(Long userId, String baseId, boolean write, boolean lock) {
        if (baseId == null || baseId.isBlank()) throw new BusinessException(404, "KNOWLEDGE_BASE_NOT_FOUND");
        List<BaseRow> rows = jdbc.query("SELECT id,scope,owner_user_id,name,description,enabled,version "
                        + "FROM ai_knowledge_base WHERE id=? "
                        + "AND (scope IN ('SYSTEM','SHARED') OR (scope='USER' AND owner_user_id=?))" + (lock ? " FOR UPDATE" : ""),
                (rs, row) -> baseRow(rs), baseId, userId);
        if (rows.isEmpty()) throw new BusinessException(404, "KNOWLEDGE_BASE_NOT_FOUND");
        BaseRow row = rows.get(0);
        if ("SYSTEM".equals(row.scope())) {
            if (write) throw new BusinessException(403, "SYSTEM_KNOWLEDGE_READ_ONLY");
            return row;
        }
        return row;
    }

    private void replaceAgentKeys(String baseId, List<String> agentKeys) {
        jdbc.update("DELETE FROM ai_knowledge_base_agent WHERE knowledge_base_id=?", baseId);
        for (String key : normalizedAgentKeys(agentKeys)) {
            jdbc.update("INSERT INTO ai_knowledge_base_agent(knowledge_base_id,agent_key) VALUES(?,?)",
                    baseId, key);
        }
    }

    private List<String> normalizedAgentKeys(List<String> agentKeys) {
        if (agentKeys == null || agentKeys.isEmpty()) return List.of();
        Set<String> result = new LinkedHashSet<>();
        for (String raw : agentKeys) {
            String key = raw == null ? "" : raw.strip();
            if (!AgentDefinitionCatalog.KEYS.contains(key)) {
                throw new BusinessException(400, "INVALID_AGENT_KEY");
            }
            result.add(key);
        }
        return List.copyOf(result);
    }

    private int nextSortOrder(String baseId, int count) {
        Integer max = jdbc.queryForObject("SELECT MAX(sort_order) FROM ai_knowledge_entry WHERE knowledge_base_id=?",
                Integer.class, baseId);
        int last = max == null ? -1 : max;
        if ((long) last + count > Integer.MAX_VALUE) {
            throw new BusinessException(409, "KNOWLEDGE_SORT_ORDER_EXHAUSTED");
        }
        return last + 1;
    }

    private static void checkVersion(Long expected, long current, String conflict) {
        if (expected == null) return;
        if (expected < 0) throw new BusinessException(400, "KNOWLEDGE_INVALID_VERSION");
        if (expected != current) throw new BusinessException(409, conflict);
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
                .orElseThrow(() -> new BusinessException(404, "KNOWLEDGE_ENTRY_NOT_FOUND"));
    }

    private BaseView baseView(ResultSet rs) throws SQLException {
        String id = rs.getString("id");
        return new BaseView(id, rs.getString("scope"),
                rs.getObject("owner_user_id", Long.class), rs.getString("name"),
                rs.getString("description"), rs.getBoolean("enabled"),
                "SYSTEM".equals(rs.getString("scope")), agentKeys(id),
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
        return local.toInstant(ZoneOffset.UTC);
    }

    private static void requireUser(Long userId) {
        if (userId == null || userId <= 0) throw new BusinessException(401, "User authentication required");
    }

    private static String requiredName(String value) {
        String text = value == null ? "" : value.strip();
        if (text.isBlank()) throw new BusinessException(400, "KNOWLEDGE_BASE_NAME_REQUIRED");
        if (text.length() > MAX_NAME) throw new BusinessException(400, "KNOWLEDGE_BASE_NAME_TOO_LONG");
        return text;
    }

    private static String requiredTitle(String value) {
        String text = value == null ? "" : value.strip();
        if (text.isBlank()) throw new BusinessException(400, "KNOWLEDGE_ENTRY_TITLE_REQUIRED");
        if (text.length() > MAX_TITLE) throw new BusinessException(400, "KNOWLEDGE_ENTRY_TITLE_TOO_LONG");
        return text;
    }

    private static String requiredContent(String value) {
        String text = value == null ? "" : value.strip();
        if (text.isBlank()) throw new BusinessException(400, "KNOWLEDGE_ENTRY_CONTENT_REQUIRED");
        if (text.length() > MAX_CONTENT) throw new BusinessException(400, "KNOWLEDGE_ENTRY_CONTENT_TOO_LONG");
        return text;
    }

    private static String bounded(String value, int max) {
        if (value == null) return null;
        String text = value.strip();
        if (text.length() > max) throw new BusinessException(400, "KNOWLEDGE_FIELD_TOO_LONG");
        return text.isBlank() ? null : text;
    }
}
