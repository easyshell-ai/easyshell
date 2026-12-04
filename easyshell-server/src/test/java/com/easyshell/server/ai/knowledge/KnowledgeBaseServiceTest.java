package com.easyshell.server.ai.knowledge;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.support.TemplateH2Database;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("Custom knowledge base ownership, import and Agent visibility")
class KnowledgeBaseServiceTest {
    private JdbcTemplate jdbc;
    private KnowledgeBaseService service;
    private TransactionTemplate tx;

    @BeforeEach
    void setup() {
        var dataSource = new DriverManagerDataSource(
                TemplateH2Database.newUrl(";MODE=MySQL;DATABASE_TO_LOWER=TRUE"), "sa", "");
        jdbc = new JdbcTemplate(dataSource);
        jdbc.update("INSERT INTO ai_knowledge_base VALUES('kb_system','SYSTEM',NULL,'System guide',"
                + "'English reference',TRUE,0,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)");
        jdbc.update("INSERT INTO ai_knowledge_entry VALUES('kbe_system','kb_system','System workflow',"
                + "'When publishing','Use validate then save.',TRUE,0,0,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)");
        service = new KnowledgeBaseService(jdbc);
        tx = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
    }

    @Test
    void systemBaseIsReadableButNeverWritable() {
        assertThat(service.listBases(7L)).extracting(KnowledgeBaseService.BaseView::scope)
                .contains("SYSTEM");
        assertThatThrownBy(() -> service.updateBase(7L, "kb_system", new KnowledgeBaseService.BasePatch()))
                .isInstanceOfSatisfying(BusinessException.class,
                        failure -> assertThat(failure.getCode()).isEqualTo(403));
    }

    @Test
    void sharedBaseIsVisibleAcrossAccountsAndStillHonorsAgentVisibility() {
        var base = service.createBase(7L, new KnowledgeBaseService.BaseRequest(
                "Team runbook", "Operations notes", true, List.of("operations")));
        service.createEntry(7L, base.id(), new KnowledgeBaseService.EntryRequest(
                "Host onboarding", "When adding a host", "Use addHost with an uploaded key.", true, 0));

        assertThat(service.search(7L, "operations", "uploaded key", null, 5))
                .extracting(KnowledgeBaseService.SearchHit::title)
                .contains("Host onboarding");
        assertThat(service.search(7L, "security", "uploaded key", null, 5)).isEmpty();
        assertThat(base.scope()).isEqualTo("SHARED");
        assertThat(service.listBases(8L)).extracting(KnowledgeBaseService.BaseView::id).contains(base.id());
        assertThat(service.search(8L, "operations", "uploaded key", base.id(), 5)).hasSize(1);
        var rename = new KnowledgeBaseService.BasePatch();
        rename.setName("Shared runbook");
        assertThat(service.updateBase(8L, base.id(), rename).name()).isEqualTo("Shared runbook");
        assertThat(service.search(7L, null, "uploaded key", base.id(), 5)).isEmpty();
        assertThat(service.search(7L, "  ", "uploaded key", base.id(), 5)).isEmpty();
        assertThat(service.search(7L, "unknown", "uploaded key", base.id(), 5)).isEmpty();
        assertThat(service.search(7L, "operations", "workflow", null, 5))
                .extracting(KnowledgeBaseService.SearchHit::knowledgeBaseName)
                .contains("System guide");
    }

    @Test
    void legacyPersonalBasesRemainPrivate() {
        jdbc.update("INSERT INTO ai_knowledge_base VALUES('kb_private','USER',7,'Personal notes',"
                + "NULL,TRUE,0,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)");
        service.createEntry(7L, "kb_private", new KnowledgeBaseService.EntryRequest("Personal", null, "private marker", true, 0));
        assertThat(service.listBases(8L)).extracting(KnowledgeBaseService.BaseView::id).doesNotContain("kb_private");
        assertThat(service.search(8L, null, "private marker", null, 5)).isEmpty();
        assertThatThrownBy(() -> service.deleteBase(8L, "kb_private")).isInstanceOf(BusinessException.class);
    }

    @Test
    void basePatchKeepsOmittedValuesAndRequiresAnExplicitEmptyAllowListToClear() {
        var base = service.createBase(7L, new KnowledgeBaseService.BaseRequest(
                "Old name", "Keep me", false, List.of("operations")));
        var rename = new KnowledgeBaseService.BasePatch();
        rename.setName("New name");
        rename.setExpectedVersion(base.version());
        var updated = tx.execute(status -> service.updateBase(7L, base.id(), rename));
        assertThat(updated.name()).isEqualTo("New name");
        assertThat(updated.description()).isEqualTo("Keep me");
        assertThat(updated.enabled()).isFalse();
        assertThat(updated.agentKeys()).containsExactly("operations");
        assertThatThrownBy(() -> tx.execute(status -> service.updateBase(7L, base.id(), rename)))
                .isInstanceOfSatisfying(BusinessException.class, failure -> assertThat(failure.getCode()).isEqualTo(409));
        assertThatThrownBy(() -> service.updateBase(8L, base.id(), rename))
                .isInstanceOfSatisfying(BusinessException.class, failure -> assertThat(failure.getCode()).isEqualTo(409));

        var invalid = new KnowledgeBaseService.BasePatch();
        invalid.setAgentKeys(List.of(" ", "unknown"));
        assertThatThrownBy(() -> tx.execute(status -> service.updateBase(7L, base.id(), invalid)))
                .isInstanceOfSatisfying(BusinessException.class, failure -> assertThat(failure.getCode()).isEqualTo(400));
        assertThat(service.agentKeys(base.id())).containsExactly("operations");

        service.createEntry(7L, base.id(), new KnowledgeBaseService.EntryRequest(
                "Unique phrase", null, "Useful content", true, 0));
        assertThat(service.search(7L, "operations", "unique phrase", base.id(), 5)).isEmpty();
        var clear = new KnowledgeBaseService.BasePatch();
        clear.setDescription(null);
        clear.setEnabled(true);
        clear.setAgentKeys(List.of());
        updated = tx.execute(status -> service.updateBase(7L, base.id(), clear));
        assertThat(updated.description()).isNull();
        assertThat(updated.agentKeys()).isEmpty();
        assertThat(service.search(7L, null, "unique phrase", base.id(), 5)).hasSize(1);
    }

    @Test
    void entryPatchKeepsSortOrderAndRejectsCompetingEditsAtTheSameVersion() throws Exception {
        var base = service.createBase(7L, new KnowledgeBaseService.BaseRequest("Runbook", null, true, null));
        var entry = service.createEntry(7L, base.id(), new KnowledgeBaseService.EntryRequest(
                "Old title", "Some context", "Keep the body", false, 42));
        var executor = Executors.newFixedThreadPool(2);
        try {
            List<Callable<Integer>> edits = List.of(
                    () -> renameEntry(base, entry, "First edit"), () -> renameEntry(base, entry, "Second edit"));
            var results = executor.invokeAll(edits, 10, TimeUnit.SECONDS);
            assertThat(List.of(results.get(0).get(), results.get(1).get())).containsExactlyInAnyOrder(200, 409);
        } finally {
            executor.shutdownNow();
        }
        var updated = service.listEntries(7L, base.id()).get(0);
        assertThat(updated.title()).isIn("First edit", "Second edit");
        assertThat(updated.whenToUse()).isEqualTo("Some context");
        assertThat(updated.content()).isEqualTo("Keep the body");
        assertThat(updated.enabled()).isFalse();
        assertThat(updated.sortOrder()).isEqualTo(42);
        assertThat(service.search(7L, "expert", "keep the body", base.id(), 5)).isEmpty();

        var clear = new KnowledgeBaseService.EntryPatch();
        clear.setWhenToUse(null);
        assertThat(tx.execute(status -> service.updateEntry(7L, base.id(), entry.id(), clear)).whenToUse()).isNull();
    }

    private int renameEntry(KnowledgeBaseService.BaseView base, KnowledgeBaseService.EntryView entry, String title) {
        var patch = new KnowledgeBaseService.EntryPatch();
        patch.setTitle(title);
        patch.setExpectedVersion(entry.version());
        try {
            tx.executeWithoutResult(status -> service.updateEntry(7L, base.id(), entry.id(), patch));
            return 200;
        } catch (BusinessException conflict) {
            return conflict.getCode();
        }
    }

    @Test
    void entryListingIsPagedAndCountsTheWholeBase() {
        var base = service.createBase(7L, new KnowledgeBaseService.BaseRequest(
                "Paged", null, true, List.of()));
        for (int i = 0; i < 3; i++) {
            service.createEntry(7L, base.id(), new KnowledgeBaseService.EntryRequest(
                    "Entry " + i, null, "content " + i, true, i));
        }

        var first = service.listEntriesPage(7L, base.id(), 0, 2);
        var second = service.listEntriesPage(7L, base.id(), 1, 2);

        assertThat(first.total()).isEqualTo(3);
        assertThat(first.items()).hasSize(2);
        assertThat(second.items()).hasSize(1);
    }

    @Test
    void managementSearchFiltersBeforePagingAndFindsDisabledEntries() {
        var base = service.createBase(7L, new KnowledgeBaseService.BaseRequest("Paged", null, false, List.of("security")));
        for (int i = 0; i < 5; i++) {
            service.createEntry(7L, base.id(), new KnowledgeBaseService.EntryRequest(
                    "Entry " + i, null, i < 3 ? "Other" : "Find A_B% here", false, i));
        }
        var first = service.listEntriesPage(7L, base.id(), 0, 1, " a_b% ");
        var second = service.listEntriesPage(7L, base.id(), 1, 1, "a_b%");
        assertThat(first.total()).isEqualTo(2);
        assertThat(first.totalPages()).isEqualTo(2);
        assertThat(first.items()).extracting(KnowledgeBaseService.EntryView::title).containsExactly("Entry 3");
        assertThat(second.items()).extracting(KnowledgeBaseService.EntryView::title).containsExactly("Entry 4");
        assertThat(service.listEntriesPage(7L, base.id(), Integer.MAX_VALUE, 200).items()).isEmpty();
        assertThat(service.listEntriesPage(8L, base.id(), 0, 1, "a_b%")).isEqualTo(first);
    }

    @Test
    void searchRanksBeforeLimitingAndReturnsAWindowAroundALateMatch() {
        var base = service.createBase(7L, new KnowledgeBaseService.BaseRequest("Reference", null, true, null));
        var best = service.createEntry(7L, base.id(), new KnowledgeBaseService.EntryRequest(
                "Render marker", null, "First paragraph. " + "prefix ".repeat(10000)
                + "Render marker " + "suffix ".repeat(1000), true, null));
        for (int i = 0; i < 12; i++) {
            service.createEntry(7L, base.id(), new KnowledgeBaseService.EntryRequest(
                    "Entry " + i, null, "Body with a render marker.", true, null));
        }

        var hits = service.search(7L, null, "RENDER MARKER", base.id(), Integer.MAX_VALUE);
        assertThat(hits).hasSize(10);
        assertThat(hits.get(0).entryId()).isEqualTo(best.id());
        assertThat(hits.get(0).snippet()).startsWith("...").endsWith("...")
                .contains("Render marker").doesNotContain("First paragraph").hasSize(1000);
        assertThat(service.search(7L, null, "render marker", base.id(), 1)).containsExactly(hits.get(0));
        assertThat(service.search(7L, null, "%", base.id(), 1)).isEmpty();
        assertThatThrownBy(() -> service.search(7L, null, "a".repeat(257), base.id(), 1))
                .isInstanceOfSatisfying(BusinessException.class, failure -> assertThat(failure.getCode()).isEqualTo(400));
    }

    @Test
    void markdownPreviewAndImportShareFencedHeadingParsingAndAppendOrder() {
        var base = service.createBase(7L, new KnowledgeBaseService.BaseRequest(
                "Imported", null, true, List.of()));
        service.createEntry(7L, base.id(), new KnowledgeBaseService.EntryRequest("Old", null, "Body", true, 5));
        var request = new KnowledgeBaseService.ImportRequest("""
                ## One ##
                This is ## inline.
                ### Subheading
                ````text
                ```
                ## Inside the code fence
                ````
                ~~~
                ## Inside the tilde fence
                ~~~
                   ## Two
                    indented code
                """, "##", "Imported reference");

        var preview = service.previewImport(7L, base.id(), request);
        assertThat(service.listEntries(7L, base.id())).hasSize(1);
        var created = tx.execute(status -> service.importEntries(7L, base.id(), request));

        assertThat(created).extracting(KnowledgeBaseService.EntryView::title)
                .containsExactly("One", "Two");
        assertThat(created).extracting(KnowledgeBaseService.EntryView::sortOrder).containsExactly(6, 7);
        assertThat(created.stream().map(e -> new KnowledgeBaseService.ImportBlock(e.title(), e.whenToUse(), e.content())))
                .containsExactlyElementsOf(preview);
        assertThat(preview.get(0).content()).contains("### Subheading", "This is ## inline.",
                "## Inside the code fence", "## Inside the tilde fence");
        assertThat(preview.get(1).content()).isEqualTo("    indented code");
        assertThat(service.previewImport(7L, base.id(), new KnowledgeBaseService.ImportRequest(
                "# Part A\nText[.*]# Part B\nOther", "[.*]", null)))
                .extracting(KnowledgeBaseService.ImportBlock::title).containsExactly("Part A", "Part B");
        assertThatThrownBy(() -> service.previewImport(7L, "kb_system", request))
                .isInstanceOfSatisfying(BusinessException.class, failure -> assertThat(failure.getCode()).isEqualTo(403));
    }
}
