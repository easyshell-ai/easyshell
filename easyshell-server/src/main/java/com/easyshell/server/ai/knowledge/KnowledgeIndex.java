package com.easyshell.server.ai.knowledge;

import com.easyshell.server.ai.knowledge.KnowledgeChunker.Block;
import com.easyshell.server.ai.knowledge.KnowledgeChunker.Rule;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;

/** Rules survive legacy edits; only the entry is authoritative for text, enablement and revision. */
final class KnowledgeIndex {
    record Settings(Rule rule, Long operatedBy) { }

    private final JdbcTemplate jdbc;

    KnowledgeIndex(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    static Rule rule(ResultSet rs) throws SQLException {
        return rs.getString("split_mode") == null ? KnowledgeChunker.DEFAULT
                : new Rule(rs.getString("split_mode"), rs.getInt("heading_level"), rs.getString("split_delimiter"));
    }

    Settings settings(String id) {
        return jdbc.query("""
                SELECT split_mode,heading_level,split_delimiter,operated_by
                FROM ai_knowledge_document WHERE entry_id=?
                """, (rs, row) -> new Settings(rule(rs), rs.getObject("operated_by", Long.class)), id)
                .stream().findFirst().orElse(new Settings(KnowledgeChunker.DEFAULT, null));
    }

    void index(KnowledgeBaseService.EntryView entry, Long actor, Rule rule) {
        replace(entry.id(), entry.version(), actor, rule,
                KnowledgeChunker.compatible(entry.title(), entry.content(), rule), null);
    }

    // The caller owns the entry lock. Replacement, source edits and the visibility switch commit together.
    void replace(String id, long version, Long actor, Rule rule, List<Block> blocks, String error) {
        String hash = rule.hash();
        jdbc.update("DELETE FROM ai_knowledge_document WHERE entry_id=?", id);
        jdbc.update("""
                INSERT INTO ai_knowledge_document(entry_id,entry_version,split_mode,heading_level,split_delimiter,
                    parser_version,rule_hash,block_count,operated_by,index_error,retry_after_ms)
                VALUES(?,?,?,?,?,?,?,?,?,?,?)
                """, id, version, rule.mode(), rule.headingLevel(), rule.delimiter(), KnowledgeChunker.VERSION,
                hash, blocks.size(), actor, error, error == null ? null : System.currentTimeMillis() + 60_000);
        for (int i = 0; i < blocks.size(); i += 64) {
            var batch = blocks.subList(i, Math.min(i + 64, blocks.size())).stream()
                    .map(b -> new Object[]{id, version, hash, b.ordinal(), b.title(), b.document(),
                            b.firstLine(), b.lastLine(), b.hash(), KnowledgeTerms.normalize(b.content())}).toList();
            jdbc.batchUpdate("""
                    INSERT INTO ai_knowledge_block(entry_id,entry_version,rule_hash,block_no,heading,document_heading,
                        first_line,last_line,block_hash,search_body)
                    VALUES(?,?,?,?,?,?,?,?,?,?)
                    """, batch);
        }
    }
}
