package com.easyshell.server.ai.knowledge;

import com.easyshell.server.common.exception.BusinessException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;

/** Each published document is its own durable checkpoint, including after restarts or parser upgrades. */
@Slf4j
@Component
@ConditionalOnProperty(name = "easyshell.knowledge.backfill", matchIfMissing = true)
class KnowledgeIndexWorker {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final KnowledgeIndex index;

    KnowledgeIndexWorker(JdbcTemplate jdbc, PlatformTransactionManager transactions) {
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(transactions);
        this.index = new KnowledgeIndex(jdbc);
    }

    private static final String PENDING = """
            FROM ai_knowledge_entry e JOIN ai_knowledge_base b ON b.id=e.knowledge_base_id
            LEFT JOIN ai_knowledge_document d ON d.entry_id=e.id
            WHERE b.enabled=1 AND e.enabled=1 AND (d.entry_id IS NULL OR d.parser_version<?
                OR (d.parser_version=? AND (d.entry_version<>e.version
                    OR (d.index_error IS NOT NULL AND d.retry_after_ms<=?))))
            """;

    @Scheduled(initialDelay = 10_000, fixedDelayString = "${easyshell.knowledge.backfill-delay-ms:5000}")
    public void backfill() {
        var ids = jdbc.queryForList("SELECT e.id " + PENDING + " ORDER BY e.id LIMIT 16",
                String.class, KnowledgeChunker.VERSION, KnowledgeChunker.VERSION, System.currentTimeMillis());
        for (String id : ids) {
            if (Thread.currentThread().isInterrupted()) break;
            try {
                rebuild(id);
            } catch (RuntimeException failure) {
                log.warn("Knowledge indexing failed for {}: {}", id, failure.getClass().getSimpleName());
            }
        }
    }

    record Snapshot(String id, long version, String title, String content, KnowledgeChunker.Rule rule, Long actor) { }

    void rebuild(String id) {
        var entries = jdbc.query("""
                SELECT e.id,e.version,e.title,e.content,d.split_mode,d.heading_level,d.split_delimiter,d.operated_by
                """ + PENDING + " AND e.id=?", (rs, n) -> new Snapshot(rs.getString("id"), rs.getLong("version"),
                rs.getString("title"), rs.getString("content"), KnowledgeIndex.rule(rs),
                rs.getObject("operated_by", Long.class)), KnowledgeChunker.VERSION, KnowledgeChunker.VERSION,
                System.currentTimeMillis(), id);
        if (entries.isEmpty()) return;
        var entry = entries.get(0);
        try {
            publish(entry, KnowledgeChunker.compatible(entry.title(), entry.content(), entry.rule()), null);
        } catch (BusinessException failure) {
            publish(entry, List.of(), failure.getErrorCode() == null ? "KNOWLEDGE_INDEX_FAILED" : failure.getErrorCode());
        } catch (DataIntegrityViolationException failure) {
            publish(entry, List.of(), "KNOWLEDGE_INDEX_FAILED");
        }
    }

    void publish(Snapshot entry, List<KnowledgeChunker.Block> blocks, String error) {
        tx.executeWithoutResult(status -> {
            var current = jdbc.query("SELECT d.split_mode,d.heading_level,d.split_delimiter " + PENDING
                            + " AND e.id=? AND e.version=? FOR UPDATE", (rs, n) -> KnowledgeIndex.rule(rs),
                    KnowledgeChunker.VERSION, KnowledgeChunker.VERSION, System.currentTimeMillis(),
                    entry.id(), entry.version());
            if (!current.isEmpty() && current.get(0).equals(entry.rule())) {
                index.replace(entry.id(), entry.version(), entry.actor(), entry.rule(), blocks, error);
            }
        });
    }
}
