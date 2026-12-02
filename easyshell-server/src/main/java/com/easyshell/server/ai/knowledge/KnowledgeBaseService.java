package com.easyshell.server.ai.knowledge;

import com.easyshell.server.common.exception.BusinessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Owner-scoped custom knowledge bases plus a read-only system base.
 *
 * <p>System bases are seeded in English and always visible. User bases are visible only to
 * their owner; an optional Agent allow-list narrows which Agent profiles may retrieve them.
 * Search is keyword based so it works without an embedding provider; the existing vector
 * knowledge tool remains available for user documents when configured.</p>
 */
@Service
public class KnowledgeBaseService {

    private static final int MAX_NAME = 128;
    private static final int MAX_DESCRIPTION = 1000;
    private static final int MAX_TITLE = 255;
    private static final int MAX_WHEN = 1000;
    private static final int MAX_CONTENT = 2_000_000;
    private static final int MAX_IMPORT_BLOCKS = 200;
    private static final int MAX_AGENT_KEYS = 20;

    private final JdbcTemplate jdbc;

    public KnowledgeBaseService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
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

    public record ImportRequest(String content, String delimiter, String whenToUse) { }

    public record SearchHit(String knowledgeBaseId, String knowledgeBaseName, String entryId,
                            String title, String whenToUse, String content, int score) { }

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
                        WHERE b.scope='SYSTEM' OR (b.scope='USER' AND b.owner_user_id=?)
                        ORDER BY CASE WHEN b.scope='SYSTEM' THEN 0 ELSE 1 END,
                                 b.updated_at DESC,b.id
                        """,
                (rs, row) -> baseView(rs), userId);
    }

    public List<EntryView> listEntries(Long userId, String baseId) {
        return listEntriesPage(userId, baseId, 0, 2000).items();
    }

    public EntryPage listEntriesPage(Long userId, String baseId, int page, int size) {
        requireUser(userId);
        requireBase(userId, baseId, false);
        int safePage = Math.max(0, page);
        int safeSize = Math.max(1, Math.min(size <= 0 ? 50 : size, 200));
        Long total = jdbc.queryForObject("SELECT COUNT(*) FROM ai_knowledge_entry "
                + "WHERE knowledge_base_id=?", Long.class, baseId);
        long count = total == null ? 0L : total;
        List<EntryView> items = jdbc.query("""
                        SELECT id,knowledge_base_id,title,when_to_use,content,enabled,sort_order,
                               version,created_at,updated_at
                        FROM ai_knowledge_entry
                        WHERE knowledge_base_id=?
                        ORDER BY sort_order,id
                        LIMIT ? OFFSET ?
                        """,
                (rs, row) -> entryView(rs), baseId, safeSize, safePage * safeSize);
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
                        VALUES(?,'USER',?,?,?,?,0,CURRENT_TIMESTAMP(6),CURRENT_TIMESTAMP(6))
                        """,
                id, userId, name, description, request == null || !Boolean.FALSE.equals(request.enabled()));
        replaceAgentKeys(id, request == null ? null : request.agentKeys());
        return base(userId, id);
    }

    @Transactional
    public BaseView updateBase(Long userId, String baseId, BaseRequest request) {
        requireUser(userId);
        requireBase(userId, baseId, true);
        String name = requiredName(request == null ? null : request.name());
        String description = bounded(request == null ? null : request.description(), MAX_DESCRIPTION);
        boolean enabled = request == null || !Boolean.FALSE.equals(request.enabled());
        int updated = jdbc.update("""
                        UPDATE ai_knowledge_base
                        SET name=?,description=?,enabled=?,version=version+1,updated_at=CURRENT_TIMESTAMP(6)
                        WHERE id=? AND scope='USER' AND owner_user_id=?
                        """,
                name, description, enabled, baseId, userId);
        if (updated != 1) throw new BusinessException(404, "KNOWLEDGE_BASE_NOT_FOUND");
        if (request != null) replaceAgentKeys(baseId, request.agentKeys());
        return base(userId, baseId);
    }

    @Transactional
    public void deleteBase(Long userId, String baseId) {
        requireUser(userId);
        requireBase(userId, baseId, true);
        jdbc.update("DELETE FROM ai_knowledge_base WHERE id=? AND scope='USER' AND owner_user_id=?",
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
                ? Math.max(0, request.sortOrder()) : nextSortOrder(baseId);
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
    public EntryView updateEntry(Long userId, String baseId, String entryId, EntryRequest request) {
        requireUser(userId);
        requireBase(userId, baseId, true);
        String title = requiredTitle(request == null ? null : request.title());
        String when = bounded(request == null ? null : request.whenToUse(), MAX_WHEN);
        String content = requiredContent(request == null ? null : request.content());
        boolean enabled = request == null || !Boolean.FALSE.equals(request.enabled());
        int sortOrder = request != null && request.sortOrder() != null
                ? Math.max(0, request.sortOrder()) : 0;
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
        String content = requiredContent(request == null ? null : request.content());
        String delimiter = request == null ? null : request.delimiter();
        if (delimiter == null || delimiter.isBlank()) delimiter = "##";
        delimiter = delimiter.trim();
        if (delimiter.length() > 32) throw new BusinessException(400, "DELIMITER_TOO_LONG");
        String when = bounded(request == null ? null : request.whenToUse(), MAX_WHEN);
        String[] blocks = content.split(Pattern.quote(delimiter));
        int sortOrder = nextSortOrder(baseId);
        List<EntryView> created = new ArrayList<>();
        for (String raw : blocks) {
            String block = raw == null ? "" : raw.strip();
            if (block.isBlank()) continue;
            if (created.size() >= MAX_IMPORT_BLOCKS) {
                throw new BusinessException(400, "TOO_MANY_IMPORT_BLOCKS");
            }
            String[] lines = block.split("\\R", 2);
            String title = lines[0].replaceFirst("^#+\\s*", "").strip();
            if (title.isBlank()) title = "Imported block " + (created.size() + 1);
            if (title.length() > MAX_TITLE) title = title.substring(0, MAX_TITLE);
            String body = lines.length > 1 ? lines[1].strip() : block;
            if (body.isBlank()) body = block;
            String id = "kbe_" + UUID.randomUUID().toString().replace("-", "").substring(0, 20);
            jdbc.update("""
                            INSERT INTO ai_knowledge_entry(id,knowledge_base_id,title,when_to_use,content,
                                                           enabled,sort_order,version,created_at,updated_at)
                            VALUES(?,?,?,?,?,1,?,0,CURRENT_TIMESTAMP(6),CURRENT_TIMESTAMP(6))
                            """,
                    id, baseId, title, when, body, sortOrder++);
            created.add(entry(baseId, id));
        }
        if (created.isEmpty()) throw new BusinessException(400, "NO_KNOWLEDGE_BLOCKS");
        touchBase(baseId);
        return created;
    }

    /**
     * Keyword search used by the AI tool. System bases and the owner's bases are eligible;
     * a base with no Agent rows is available to all Agents, otherwise only to listed keys.
     */
    public List<SearchHit> search(Long userId, String agentKey, String query,
                                  String knowledgeBaseId, int requestedLimit) {
        requireUser(userId);
        String normalized = query == null ? "" : query.strip().toLowerCase(Locale.ROOT);
        if (normalized.isBlank()) return List.of();
        int limit = Math.max(1, Math.min(requestedLimit <= 0 ? 5 : requestedLimit, 10));
        List<BaseRow> bases = accessibleBases(userId, agentKey, knowledgeBaseId);
        if (bases.isEmpty()) return List.of();
        Map<String, String> names = new LinkedHashMap<>();
        List<Object> args = new ArrayList<>();
        StringBuilder placeholders = new StringBuilder();
        for (BaseRow base : bases) {
            if (placeholders.length() > 0) placeholders.append(',');
            placeholders.append('?');
            args.add(base.id());
            names.put(base.id(), base.name());
        }
        StringBuilder sql = new StringBuilder(
                "SELECT id,knowledge_base_id,title,when_to_use,content,updated_at "
                        + "FROM ai_knowledge_entry WHERE enabled=1 AND knowledge_base_id IN (")
                .append(placeholders).append(')');
        List<String> tokens = searchTokens(normalized);
        if (!tokens.isEmpty()) {
            sql.append(" AND (");
            for (int i = 0; i < tokens.size(); i++) {
                if (i > 0) sql.append(" OR ");
                sql.append("LOWER(title) LIKE ? OR LOWER(COALESCE(when_to_use,'')) LIKE ? "
                        + "OR LOWER(content) LIKE ?");
                String like = "%" + tokens.get(i) + "%";
                args.add(like); args.add(like); args.add(like);
            }
            sql.append(')');
        }
        sql.append(" ORDER BY updated_at DESC,id");
        List<SearchHit> candidates = jdbc.query(sql.toString(), (rs, row) -> {
            String content = rs.getString("content");
            int score = score(normalized, rs.getString("title"), rs.getString("when_to_use"), content);
            if (score <= 0) return null;
            return new SearchHit(rs.getString("knowledge_base_id"),
                    names.getOrDefault(rs.getString("knowledge_base_id"), ""),
                    rs.getString("id"), rs.getString("title"),
                    rs.getString("when_to_use"), content, score);
        }, args.toArray());
        return candidates.stream()
                .filter(Objects::nonNull)
                .sorted(Comparator.comparingInt(SearchHit::score).reversed())
                .limit(limit)
                .toList();
    }

    /** Agent keys allowed to see a base; an empty list means all Agents. */
    public List<String> agentKeys(String baseId) {
        return jdbc.query("SELECT agent_key FROM ai_knowledge_base_agent "
                        + "WHERE knowledge_base_id=? ORDER BY agent_key",
                (rs, row) -> rs.getString(1), baseId);
    }

    private List<BaseRow> accessibleBases(Long userId, String agentKey, String baseId) {
        String sql = """
                SELECT b.id,b.scope,b.owner_user_id,b.name,b.description,b.enabled,b.version
                FROM ai_knowledge_base b
                WHERE b.enabled=1
                  AND (b.scope='SYSTEM' OR (b.scope='USER' AND b.owner_user_id=?))
                  AND (? IS NULL OR b.id=?)
                  AND (NOT EXISTS (SELECT 1 FROM ai_knowledge_base_agent a
                                   WHERE a.knowledge_base_id=b.id)
                       OR ? IS NULL
                       OR EXISTS (SELECT 1 FROM ai_knowledge_base_agent a
                                  WHERE a.knowledge_base_id=b.id AND a.agent_key=?))
                ORDER BY CASE WHEN b.scope='SYSTEM' THEN 0 ELSE 1 END,b.name
                """;
        String filter = baseId == null || baseId.isBlank() ? null : baseId;
        return jdbc.query(sql, (rs, row) -> baseRow(rs), userId, filter, filter, agentKey, agentKey);
    }

    private static List<String> searchTokens(String query) {
        Set<String> tokens = new LinkedHashSet<>();
        if (query.length() <= 128) tokens.add(query);
        for (String token : query.split("[\\s,，。.;；:：!?！？/\\\\|()（）\\[\\]{}]+")) {
            if (token.length() >= 2 && tokens.size() < 8) tokens.add(token);
        }
        return List.copyOf(tokens);
    }

    private static int score(String query, String title, String whenToUse, String content) {
        String t = title == null ? "" : title.toLowerCase(Locale.ROOT);
        String w = whenToUse == null ? "" : whenToUse.toLowerCase(Locale.ROOT);
        String c = content == null ? "" : content.toLowerCase(Locale.ROOT);
        int score = 0;
        if (t.contains(query)) score += 12;
        if (w.contains(query)) score += 6;
        if (c.contains(query)) score += 2;
        for (String token : query.split("[\\s,，。.;；:：!?！？/\\\\|()（）\\[\\]{}]+")) {
            if (token.isBlank()) continue;
            if (t.contains(token)) score += 6;
            if (w.contains(token)) score += 3;
            if (c.contains(token)) score += 1;
        }
        return score;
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
        if (baseId == null || baseId.isBlank()) throw new BusinessException(404, "KNOWLEDGE_BASE_NOT_FOUND");
        List<BaseRow> rows = jdbc.query("SELECT id,scope,owner_user_id,name,description,enabled,version "
                        + "FROM ai_knowledge_base WHERE id=?", (rs, row) -> baseRow(rs), baseId);
        if (rows.isEmpty()) throw new BusinessException(404, "KNOWLEDGE_BASE_NOT_FOUND");
        BaseRow row = rows.get(0);
        if ("SYSTEM".equals(row.scope())) {
            if (write) throw new BusinessException(403, "SYSTEM_KNOWLEDGE_READ_ONLY");
            return row;
        }
        if (!Objects.equals(row.ownerUserId(), userId)) {
            throw new BusinessException(404, "KNOWLEDGE_BASE_NOT_FOUND");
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
            if (raw == null) continue;
            String key = raw.strip();
            if (key.isBlank()) continue;
            if (!key.matches("[A-Za-z0-9_-]{1,64}")) {
                throw new BusinessException(400, "INVALID_AGENT_KEY");
            }
            result.add(key);
            if (result.size() > MAX_AGENT_KEYS) throw new BusinessException(400, "TOO_MANY_AGENT_KEYS");
        }
        return List.copyOf(result);
    }

    private int nextSortOrder(String baseId) {
        Integer value = jdbc.queryForObject("SELECT COALESCE(MAX(sort_order),-1)+1 "
                + "FROM ai_knowledge_entry WHERE knowledge_base_id=?", Integer.class, baseId);
        return value == null ? 0 : value;
    }

    private void touchBase(String baseId) {
        jdbc.update("UPDATE ai_knowledge_base SET version=version+1,updated_at=CURRENT_TIMESTAMP(6) "
                + "WHERE id=?", baseId);
    }

    private EntryView entry(String baseId, String entryId) {
        return jdbc.query("SELECT id,knowledge_base_id,title,when_to_use,content,enabled,sort_order,"
                        + "version,created_at,updated_at FROM ai_knowledge_entry "
                        + "WHERE id=? AND knowledge_base_id=?",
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
