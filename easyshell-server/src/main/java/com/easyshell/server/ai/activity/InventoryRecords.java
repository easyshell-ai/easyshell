package com.easyshell.server.ai.activity;

import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/** Shared inventory records can appear in another operator's chat history. */
abstract class InventoryRecords extends JdbcSiteReader {
    static final int DETAIL_LIMIT = 20;
    private static final Pattern KEY = Pattern.compile("[A-Za-z0-9_-][A-Za-z0-9_.-]{0,63}");
    private static final Pattern ADDRESS = Pattern.compile("(?:[0-9]{1,3}\\.){3}[0-9]{1,3}");
    private static final Pattern NAME = Pattern.compile("[\\p{L}\\p{N}][\\p{L}\\p{M}\\p{N}._-]{0,63}");

    InventoryRecords(JdbcTemplate jdbc, String domain, String prefix, String source, String key,
                     String timestamp, String columns) {
        super(jdbc, domain, prefix, source, key, timestamp, columns);
    }

    // Composite identities include the generation, and may contain network addresses or delimiters.
    // Hash the complete key in SQL so both keyset paging and batched revalidation use the same identity.
    static String digest(JdbcTemplate jdbc, String expression) {
        String product = jdbc.execute((ConnectionCallback<String>) c -> c.getMetaData().getDatabaseProductName());
        return "H2".equals(product)
                ? "LOWER(RAWTOHEX(HASH('SHA-256',STRINGTOUTF8(" + expression + "))))"
                : "SHA2(" + expression + ",256)";
    }

    static String identifier(String value) {
        return value != null && KEY.matcher(value).matches() && !ADDRESS.matcher(value).find() ? label(value) : null;
    }

    static String name(String value, String fallback) {
        return label(value) != null && NAME.matcher(value).matches() && !ADDRESS.matcher(value).find() ? value : fallback;
    }

    @Override
    public List<Host> resolveHost(SiteReadContext context, SiteQuery query) {
        if (identifier(query.host()) == null) throw SiteQuery.invalid("HOST");
        return List.of(new Host(query.host(), query.generation()));
    }

    // Preserve the indexed equality, but also require a byte-exact ID on case-insensitive MySQL collations.
    static String target(String id, String generation, boolean includeGeneration) {
        return id + "=:host AND CAST(" + id + " AS BINARY(256))=CAST(:host AS BINARY(256))"
                + (includeGeneration ? " AND " + generation + "=:generation" : "");
    }

    static void partial(Map<String, Object> item, Map<String, String> missing) {
        if (!missing.isEmpty()) {
            item.put("coverage", "PARTIAL");
            item.put("missing", missing);
        }
    }

    static void bounded(Map<String, Object> item, String field, List<?> rows, Map<String, String> missing) {
        item.put(field, rows.stream().limit(DETAIL_LIMIT).toList());
        if (rows.size() > DETAIL_LIMIT) missing.put(field, "DETAIL_LIMIT");
    }
}
