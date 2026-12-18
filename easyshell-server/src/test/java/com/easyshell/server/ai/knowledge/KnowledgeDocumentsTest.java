package com.easyshell.server.ai.knowledge;

import com.easyshell.server.ai.knowledge.KnowledgeBaseService.DocumentRequest;
import com.easyshell.server.ai.knowledge.KnowledgeBaseService.EntryView;
import com.easyshell.server.ai.tool.KnowledgeBaseTool;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.support.TemplateH2Database;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.PreparedStatementCreator;
import org.springframework.jdbc.core.ResultSetExtractor;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class KnowledgeDocumentsTest {
    private JdbcTemplate jdbc;
    private KnowledgeBaseService knowledge;
    private KnowledgeSearchService search;
    private DataSourceTransactionManager manager;
    private TransactionTemplate tx;
    private String base;

    @BeforeEach
    void setup() {
        var data = new DriverManagerDataSource(
                TemplateH2Database.newUrl(";MODE=MySQL;DATABASE_TO_LOWER=TRUE"), "sa", "");
        jdbc = new JdbcTemplate(data);
        manager = new DataSourceTransactionManager(data);
        tx = new TransactionTemplate(manager);
        knowledge = new KnowledgeBaseService(jdbc);
        search = new KnowledgeSearchService(jdbc, List.of());
        base = knowledge.createBase(7L, new KnowledgeBaseService.BaseRequest("Library", null, true, null)).id();
    }

    @Test
    void documentAndCompatibilityImportsHaveDistinctIdentitiesAndSaveUsesThePreviewedSource() {
        String text = "    first\r\n[.*]\r\n    second  \r\n";
        var draft = draft(null, text, "LINE", "[.*]");
        var preview = knowledge.previewDocument(7L, base, draft);
        assertThat(preview.changes()).isEqualTo(new KnowledgeBaseService.Changes(2, 0, 0, 0));
        assertThat(preview.blocks()).extracting(KnowledgeBaseService.PreviewBlock::content)
                .containsExactly("    first\r\n", "    second  \r\n");
        assertThatThrownBy(() -> save(7L, draft(null, text + "changed", "LINE", "[.*]"), preview.previewDigest()))
                .isInstanceOf(BusinessException.class).hasMessage("KNOWLEDGE_PREVIEW_CHANGED");
        assertThat(knowledge.listEntries(7L, base)).isEmpty();
        EntryView doc = save(7L, draft, preview.previewDigest());
        assertThat(doc.content()).isEqualTo(text);
        var saved = knowledge.readDocument(8L, base, doc.id());
        assertThat(saved.mode()).isEqualTo("LINE");
        assertThat(saved.delimiter()).isEqualTo("[.*]");
        assertThat(saved.operatedBy()).isEqualTo(7);
        assertThat(items("first")).singleElement().satisfies(hit -> assertThat(hit)
                .containsEntry("content", preview.blocks().get(0).content())
                .containsEntry("lines", preview.blocks().get(0).lines()));
        var updated = draft(doc, text + "extra\r\n[.*]\r\nnew", "LINE", "[.*]");
        var next = knowledge.previewDocument(8L, base, updated);
        assertThat(next.changes()).isEqualTo(new KnowledgeBaseService.Changes(1, 1, 0, 1));
        save(8L, updated, next.previewDigest());
        assertThat(knowledge.readDocument(7L, base, doc.id()).operatedBy()).isEqualTo(8);
        var legacy = knowledge.importEntries(7L, base, new KnowledgeBaseService.ImportRequest(text, "[.*]", null));
        assertThat(legacy).hasSize(2);
        assertThat(knowledge.listEntries(7L, base)).hasSize(3);
        assertThat(items("first")).extracting(item -> item.get("documentId"))
                .containsExactlyInAnyOrder(doc.id(), legacy.get(0).id());
    }

    @Test
    void noVectorSearchFindsExactIdentifiersAndAliasesAndExcludesAnUnrelatedSection() {
        var entry = knowledge.createEntry(7L, base, new KnowledgeBaseService.EntryRequest("Network", null,
                "# 网关值班手册\n## 502：上游服务不可用\n核对 Kubernetes 上的 10.0.0.2:8080 /etc/proxy.conf v1.2.3\n"
                        + "## 证书\n证书到期，使用 5020 端口 10.0.0.2:8081 /etc/proxy.conf2 v1.2.30", true, 0));
        for (String query : List.of("网关报５０２怎么查", "网关 502", "Ｋ８Ｓ", "10.0.0.2:8080", "/etc/proxy.conf", "v1.2.3")) {
            assertThat(items(query)).as(query).singleElement().satisfies(item -> {
                assertThat(item).containsEntry("documentId", entry.id()).containsEntry("complete", true)
                        .containsEntry("title", "502：上游服务不可用").containsEntry("lines", List.of(2, 3));
                assertThat(item.get("snippet").toString()).contains("Kubernetes").doesNotContain("证书");
            });
        }
        assertThat(items("10.0.0.8:8080")).isEmpty();
        var tool = new KnowledgeBaseTool(knowledge, Optional.of(search)).forContext(8L, "operations", base);
        assertThat(tool.searchKnowledge("网关报502怎么查", 1)).contains(ref("502"), "Kubernetes").doesNotContain("证书");
    }

    @Test
    void cursorAndNeighborStayWithinOneBlockAndRevisionIncludingSurrogatePairsAndCrlf() {
        String longBody = "x".repeat(1999) + "🐧" + "y".repeat(1998) + "\r\n" + "z".repeat(2048)
                + " late-marker " + "q".repeat(2800) + "\r\n";
        var doc = create("## Same\r\n" + longBody + "## Same\r\nsecond\r\n", "MARKDOWN", null);
        create("## Different\noutside", "MARKDOWN", null);
        var hit = items("late-marker").get(0);
        assertThat(hit).containsEntry("complete", false).containsEntry("hasNext", true);
        assertThat(hit.get("snippet").toString()).contains("late-marker");
        String first = hit.get("blockRef").toString();
        StringBuilder combined = new StringBuilder();
        String cursor = null;
        do {
            var page = search.read(8L, first, base, "CURRENT", cursor, null);
            String part = page.get("content").toString();
            assertThat(part).hasSizeLessThanOrEqualTo(2000).doesNotEndWith("\r");
            assertThat(Character.isHighSurrogate(part.charAt(part.length() - 1))).isFalse();
            combined.append(part);
            cursor = (String) page.get("nextCursor");
        } while (cursor != null);
        assertThat(combined.toString()).isEqualTo(longBody);
        var neighbor = search.read(8L, first, base, "NEXT", null, null);
        assertThat(neighbor).containsEntry("documentId", doc.id()).containsEntry("hasNext", false)
                .containsEntry("title", "Same").containsEntry("content", "second\r\n");
        String second = neighbor.get("blockRef").toString();
        assertThat(second).isNotEqualTo(first);
        assertThat(search.read(8L, second, base, "PREVIOUS", null, null)).containsEntry("blockRef", first);
        assertThat(search.read(8L, second, base, "NEXT", null, null))
                .containsEntry("status", "UNAVAILABLE").doesNotContainKey("content");
        assertThatThrownBy(() -> search.read(8L, second, base, "CURRENT", (String) hit.get("nextCursor"), null))
                .isInstanceOf(BusinessException.class).hasMessage("KNOWLEDGE_INVALID_CURSOR");
    }

    @Test
    void ruleOnlyChangesConflictAndOldRefsCannotDriftThroughLegacyEditsDisableOrDelete() {
        String text = "## First\nneedle\n## Second\nother\n";
        var old = create(text, "MARKDOWN", null);
        String before = ref("needle");
        var edit = draft(old, text, "NONE", null);
        var preview = knowledge.previewDocument(8L, base, edit);
        assertThat(preview.changes()).isEqualTo(new KnowledgeBaseService.Changes(1, 0, 2, 0));
        var saved = save(8L, edit, preview.previewDigest());
        assertThatThrownBy(() -> save(7L, edit, preview.previewDigest()))
                .isInstanceOf(BusinessException.class).hasMessage("KNOWLEDGE_ENTRY_VERSION_CONFLICT");
        assertThat(search.read(7L, before, base, "CURRENT", null, null))
                .containsEntry("reason", "VERSION_UNAVAILABLE").doesNotContainKey("content");
        String current = ref("needle");
        assertThat(current).isNotEqualTo(before);
        assertThat(search.read(7L, current, base, null, null, null)).containsEntry("content", text);
        var patch = new KnowledgeBaseService.EntryPatch();
        patch.setContent(text.replace("needle", "replacement"));
        tx.executeWithoutResult(s -> knowledge.updateEntry(7L, base, saved.id(), patch));
        assertThat(items("needle")).isEmpty();
        assertThat(search.read(7L, current, null, null, null, null)).doesNotContainKey("content");
        String latest = ref("replacement");
        assertThat(knowledge.readDocument(7L, base, saved.id()).mode()).isEqualTo("NONE");
        patch.setEnabled(false);
        tx.executeWithoutResult(s -> knowledge.updateEntry(7L, base, saved.id(), patch));
        assertThat(items("replacement")).isEmpty();
        assertThat(search.read(7L, latest, base, null, null, null)).doesNotContainKey("content");
        knowledge.deleteEntry(7L, base, saved.id());
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_knowledge_block", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_knowledge_document", Integer.class)).isZero();
    }

    @Test
    void concurrentEditsOnlyPublishTheWinningRevision() throws Exception {
        var doc = create("original", "NONE", null);
        var first = draft(doc, "onechoice", "NONE", null);
        var second = draft(doc, "twochoice", "NONE", null);
        var a = knowledge.previewDocument(7L, base, first);
        var b = knowledge.previewDocument(8L, base, second);
        var pool = Executors.newFixedThreadPool(2);
        try {
            List<Callable<Integer>> tasks = List.of(() -> attempt(7L, first, a.previewDigest()),
                    () -> attempt(8L, second, b.previewDigest()));
            var results = pool.invokeAll(tasks, 10, TimeUnit.SECONDS);
            assertThat(List.of(results.get(0).get(), results.get(1).get())).containsExactlyInAnyOrder(200, 409);
        } finally {
            pool.shutdownNow();
        }
        var winner = knowledge.readDocument(7L, base, doc.id());
        assertThat(items(winner.entry().content())).singleElement().satisfies(hit -> assertThat(hit)
                .containsEntry("revision", "1").containsEntry("content", winner.entry().content()));
        assertThat(items(winner.operatedBy() == 7L ? "twochoice" : "onechoice")).isEmpty();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_knowledge_block", Integer.class)).isOne();
    }

    @Test
    void preUpgradeDocumentsUseTheSameParserBeforeBackfillAndLateRebuildCannotOverwriteEdits() {
        jdbc.update("""
                INSERT INTO ai_knowledge_entry(id,knowledge_base_id,title,content,version)
                VALUES('old',?,'Old','## Alpha\nbefore\n## Beta\nnext',4)
                """, base);
        String before = ref("before");
        var worker = new KnowledgeIndexWorker(jdbc, manager);
        worker.backfill();
        assertThat(ref("before")).isEqualTo(before);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_knowledge_block", Integer.class)).isEqualTo(2);
        var snapshot = new KnowledgeIndexWorker.Snapshot("old", 4, "Old", "## Alpha\nbefore\n## Beta\nnext",
                KnowledgeChunker.DEFAULT, null);
        var patch = new KnowledgeBaseService.EntryPatch();
        patch.setContent("after");
        tx.executeWithoutResult(s -> knowledge.updateEntry(8L, base, "old", patch));
        worker.publish(snapshot, KnowledgeChunker.split(snapshot.title(), snapshot.content(), snapshot.rule()), null);
        assertThat(items("before")).isEmpty();
        assertThat(ref("after")).isNotEqualTo(before);
        assertThat(jdbc.queryForObject("SELECT entry_version FROM ai_knowledge_block", Long.class)).isEqualTo(5L);
        jdbc.update("UPDATE ai_knowledge_document SET parser_version=0 WHERE entry_id='old'");
        new KnowledgeIndexWorker(jdbc, manager).backfill();
        assertThat(jdbc.queryForObject("SELECT parser_version FROM ai_knowledge_document", Integer.class))
                .isEqualTo(KnowledgeChunker.VERSION);
        assertThat(knowledge.readDocument(7L, base, "old").operatedBy()).isEqualTo(8L);
        jdbc.update("UPDATE ai_knowledge_document SET parser_version=99 WHERE entry_id='old'");
        worker.backfill();
        assertThat(jdbc.queryForObject("SELECT parser_version FROM ai_knowledge_document", Integer.class))
                .isEqualTo(99);
        assertThat(search.retrieve(7L, "after", base, 1, null)).containsEntry("status", "UNAVAILABLE");
        knowledge.deleteBase(8L, base);
        worker.publish(snapshot, KnowledgeChunker.split(snapshot.title(), snapshot.content(), snapshot.rule()), null);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_knowledge_block", Integer.class)).isZero();
    }

    @Test
    void identifierMatchesAcrossMetadataAndBodyKeepOptionalRankingAndExactBoundaries() {
        var doc = create("## ＥＲＲ－７０\nplain\n## ERR-70\ngateway\n## Other\nERR-70 gateway\n## ERR-701\ngateway", "MARKDOWN", null);
        var hits = items("gateway ERR-70");
        assertThat(hits).extracting(hit -> hit.get("ordinal")).containsExactly(2, 1, 3);
        assertThat(items("ERR-70 ERR-71")).isEmpty();
        jdbc.update("DELETE FROM ai_knowledge_document WHERE entry_id=?", doc.id());
        assertThat(items("gateway ERR-70")).isEqualTo(hits);
    }

    @Test
    void pendingIndexReadsAlwaysUseTheCurrentTextRulesAndVisibility() {
        var doc = create("## ERR-70\nold text\n## ERR-71\nsecond", "MARKDOWN", null);
        jdbc.update("UPDATE ai_knowledge_document SET parser_version=0 WHERE entry_id=?", doc.id());
        assertThat(items("err-70")).hasSize(1);
        jdbc.update("UPDATE ai_knowledge_entry SET content=?,when_to_use=? WHERE id=?",
                "## ERR-72\nnew text\n## ERR-71\nsecond", "USE-42", doc.id());
        assertThat(items("err-70")).isEmpty();
        assertThat(items("use-42")).hasSize(2);
        jdbc.update("UPDATE ai_knowledge_document SET split_mode='NONE' WHERE entry_id=?", doc.id());
        assertThat(items("use-42")).hasSize(1);
        jdbc.update("UPDATE ai_knowledge_entry SET when_to_use=NULL WHERE id=?", doc.id());
        assertThat(items("use-42")).isEmpty();
        jdbc.update("UPDATE ai_knowledge_entry SET enabled=0 WHERE id=?", doc.id());
        assertThat(items("err-72")).isEmpty();
    }

    @Test
    void denseMetadataMatchesRequireAtMostTwoRankingQueriesAndKeepLateWinners() {
        var doc = create("## ERR-70\nplain\n".repeat(129) + "## ERR-70\ngateway", "MARKDOWN", null);
        jdbc.execute("SET QUERY_STATISTICS TRUE");
        assertThat(items("gateway ERR-70").get(0)).containsEntry("ordinal", 130);
        assertThat(rankingQueries()).isEqualTo(2);
        assertThat(items("ERR-70").get(0)).containsEntry("ordinal", 1);
        assertThat(rankingQueries()).isEqualTo(3);
        jdbc.update("UPDATE ai_knowledge_entry SET enabled=0 WHERE id=?", doc.id());
        assertThat(items("gateway ERR-70")).isEmpty();
    }

    private int rankingQueries() {
        return jdbc.queryForObject("""
                SELECT COALESCE(SUM(execution_count),0) FROM information_schema.query_statistics
                WHERE sql_statement LIKE 'SELECT e.id,%' AND sql_statement LIKE '%ai_knowledge_block%'
                """, Integer.class);
    }

    @Test
    void exactTermsCanBeSplitAcrossNormalizedEntryMetadataAndBody() {
        knowledge.createEntry(7L, base, new KnowledgeBaseService.EntryRequest("ＴＩＴＬＥ－７０", "ＵＳＥ－９０",
                "# Doc-80\n## Other\nnode-7\n## Another\nnode-70", true, 0));
        for (var id : List.of("title-70", "doc-80", "use-90")) {
            assertThat(items(id + " node-7")).singleElement().satisfies(hit -> assertThat(hit)
                    .containsEntry("ordinal", 1).containsEntry("content", "node-7\n"));
        }
    }

    @Test
    void disabledBetweenScansCannotPublishAPreviouslyVisibleMetadataHit() {
        var doc = create("## ERR-70\ngateway", "MARKDOWN", null);
        var changing = new JdbcTemplate(jdbc.getDataSource()) {
            private int scans;

            @Override
            public <T> T query(PreparedStatementCreator creator, ResultSetExtractor<T> extractor) {
                T result = super.query(creator, extractor);
                if (++scans == 1) jdbc.update("UPDATE ai_knowledge_entry SET enabled=0 WHERE id=?", doc.id());
                return result;
            }
        };
        var result = new LocalKnowledge(changing).search("gateway ERR-70", base, 5);
        assertThat(result.partial()).isTrue();
        assertThat(result.items()).isEmpty();
    }

    @Test
    void indexMismatchAndUnversionedSourceCorruptionDoNotLeakAReplacementThroughAnOldReference() {
        var doc = create("## Repeat\nfirst\n## Repeat\nfirst", "MARKDOWN", null);
        var hits = items("first");
        assertThat(hits).hasSize(2);
        assertThat(hits.get(0).get("blockRef")).isNotEqualTo(hits.get(1).get("blockRef"));
        String first = hits.get(0).get("blockRef").toString();
        jdbc.update("UPDATE ai_knowledge_entry SET content=? WHERE id=?", "## Replacement\nnever show this", doc.id());
        assertThat(search.read(7L, first, null, null, null, null)).containsEntry("reason", "VERSION_UNAVAILABLE")
                .doesNotContainKey("content");
        assertThat(search.retrieve(7L, "first", base, 2, null)).containsEntry("coverage", "PARTIAL")
                .containsEntry("items", List.of());
    }

    private int attempt(Long actor, DocumentRequest request, String digest) {
        try {
            save(actor, request, digest);
            return 200;
        } catch (BusinessException failure) {
            return failure.getCode();
        }
    }

    private static DocumentRequest draft(EntryView entry, String text, String mode, String delimiter) {
        return new DocumentRequest(entry == null ? null : entry.id(), entry == null ? null : entry.version(),
                "Book", null, text, true, null, mode, 2, delimiter, null);
    }

    private EntryView create(String text, String mode, String delimiter) {
        var request = draft(null, text, mode, delimiter);
        return save(7L, request, knowledge.previewDocument(7L, base, request).previewDigest());
    }

    private EntryView save(Long actor, DocumentRequest req, String digest) {
        return tx.execute(s -> knowledge.saveDocument(actor, base, new DocumentRequest(req.entryId(),
                req.expectedVersion(), req.title(), req.whenToUse(), req.content(), req.enabled(), req.sortOrder(),
                req.mode(), req.headingLevel(), req.delimiter(), digest)));
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> items(String query) {
        var result = search.retrieve(8L, query, base, 10, null);
        assertThat(result).containsEntry("coverage", "COMPLETE");
        return (List<Map<String, Object>>) result.get("items");
    }

    private String ref(String query) {
        return (String) items(query).get(0).get("blockRef");
    }
}
