package com.easyshell.server.ai.knowledge;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.support.TemplateH2Database;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.Locale;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class KnowledgeBaseSeederTest {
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
