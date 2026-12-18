package com.easyshell.server.ai.knowledge;

import com.easyshell.server.ai.activity.SiteRecordReader;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.support.TemplateH2Database;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.List;
import java.util.Locale;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class KnowledgeBaseSeederTest {
    @Test
    void installingReadersRefreshesOnlyTheLegacyMapAndUsesMetadataWithoutReadingRecords() {
        var jdbc = new JdbcTemplate(new DriverManagerDataSource(
                TemplateH2Database.newUrl(";MODE=MySQL;DATABASE_TO_LOWER=TRUE"), "sa", ""));
        var service = new KnowledgeBaseService(jdbc);
        String base = KnowledgeBaseSeeder.SYSTEM_BASE_ID;
        new KnowledgeBaseSeeder(jdbc).run(null);
        var legacy = service.readEntry(7L, base, "kbe_system_overview");
        var security = service.readEntry(7L, base, "kbe_system_security");
        assertThat(legacy.content()).isEqualTo(KnowledgeBaseSeeder.guideEntries().get(0).content());
        assertThat(security.content().replaceAll("\\s+", " "))
                .contains("`prepareSecurityInvestigation`", "keyed Build", "Only the user can submit",
                        "do not resubmit").doesNotContain("`startSecurityInvestigation`");
        assertThat(legacy.content()).contains("`prepareOpsPlan`", "`openManualOpsPlan`");
        assertThat(service.readEntry(7L, base, "kbe_system_knowledge").content().replaceAll("\\s+", " "))
                .contains("keyed Build", "Automatic retrieval is off by default", "approved terms",
                        "local checks only", "never contact the connector");

        var snapshot = reader("INVENTORY", "CURRENT");
        var dated = reader("CHANGE", "STARTED_IN_PERIOD");
        var both = reader("DATA", "CURRENT", "STARTED_IN_PERIOD");
        new KnowledgeBaseSeeder(jdbc, List.of(snapshot, dated, both)).run(null);
        var updated = service.readEntry(7L, base, legacy.id());
        assertThat(updated.version()).isEqualTo(legacy.version() + 1);
        assertThat(updated.content()).startsWith(legacy.content())
                .contains("- CURRENT: DATA, INVENTORY\n", "- STARTED_IN_PERIOD: CHANGE, DATA\n");
        new KnowledgeBaseSeeder(jdbc, List.of(both, dated, snapshot)).run(null);
        assertThat(service.readEntry(7L, base, legacy.id())).isEqualTo(updated);
        assertThat(service.readEntry(7L, base, security.id())).isEqualTo(security);
        new KnowledgeBaseSeeder(jdbc, List.of(snapshot)).run(null);
        assertThat(service.readEntry(7L, base, legacy.id()).content())
                .contains("- CURRENT: INVENTORY\n").doesNotContain("DATA", "CHANGE");
        verify(snapshot, times(3)).description();
        verify(dated, times(2)).description();
        verify(both, times(2)).description();
        verifyNoMoreInteractions(snapshot, dated, both);
    }

    private static SiteRecordReader reader(String name, String... bases) {
        var reader = mock(SiteRecordReader.class);
        when(reader.description()).thenReturn(new SiteRecordReader.Domain(name, name.toLowerCase(Locale.ROOT),
                List.of(bases), List.of(), List.of()));
        return reader;
    }

    @Test
    void refreshesShippedMetadataAndBodyOnceWhilePreservingOtherEntries() {
        var dataSource = new DriverManagerDataSource(
                TemplateH2Database.newUrl(";MODE=MySQL;DATABASE_TO_LOWER=TRUE"), "sa", "");
        var jdbc = new JdbcTemplate(dataSource);
        var seeder = new KnowledgeBaseSeeder(jdbc);
        var service = new KnowledgeBaseService(jdbc);
        String baseId = KnowledgeBaseSeeder.SYSTEM_BASE_ID;
        seeder.run(null);
        assertThat(service.search(7L, null, "Rule clusters and smart classification", baseId, 3))
                .extracting(KnowledgeBaseService.SearchHit::entryId)
                .contains("kbe_system_rule_clusters");
        var seed = KnowledgeBaseSeeder.guideEntries().get(0);
        var bodySeed = KnowledgeBaseSeeder.guideEntries().get(1);
        jdbc.update("UPDATE ai_knowledge_entry SET title=?,when_to_use=NULL,sort_order=99 WHERE id=?",
                seed.title().toLowerCase(Locale.ROOT), seed.id());
        jdbc.update("UPDATE ai_knowledge_entry SET content='Old body' WHERE id=?", bodySeed.id());
        jdbc.update("""
                INSERT INTO ai_knowledge_entry(id,knowledge_base_id,title,content,enabled,sort_order,version,created_at,updated_at)
                VALUES('operator_entry',?,'Operator reference','Keep me',true,99,4,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)
                """, baseId);
        var personal = service.createBase(7L, new KnowledgeBaseService.BaseRequest("Personal", null, true, null));
        var userEntry = service.createEntry(7L, personal.id(),
                new KnowledgeBaseService.EntryRequest("Personal note", null, "Leave alone", true, 0));
        assertThat(service.readEntry(7L, baseId, "kbe_system_rule_clusters").title())
                .isEqualTo("Rule clusters and smart classification");
        assertThatThrownBy(() -> service.readEntry(7L, personal.id(), "kbe_system_rule_clusters"))
                .isInstanceOf(BusinessException.class);
        var untouched = service.listEntries(7L, baseId).stream().filter(e -> e.id().equals("operator_entry")).findFirst().orElseThrow();

        seeder.run(null);
        var refreshed = service.listEntries(7L, baseId);
        assertThat(refreshed).filteredOn(e -> e.id().equals(seed.id())).singleElement().satisfies(e -> {
            assertThat(e.title()).isEqualTo(seed.title());
            assertThat(e.whenToUse()).isEqualTo(seed.whenToUse());
            assertThat(e.content()).isEqualTo(seed.content());
            assertThat(e.sortOrder()).isZero();
            assertThat(e.version()).isEqualTo(1);
        });
        assertThat(refreshed).filteredOn(e -> e.id().equals(bodySeed.id())).singleElement().satisfies(e -> {
            assertThat(e.content()).isEqualTo(bodySeed.content());
            assertThat(e.version()).isEqualTo(1);
        });
        assertThat(refreshed).contains(untouched);
        assertThat(service.listEntries(7L, personal.id())).containsExactly(userEntry);

        seeder.run(null);
        assertThat(service.listEntries(7L, baseId)).containsExactlyElementsOf(refreshed);
    }
}
