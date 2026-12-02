package com.easyshell.server.ai.knowledge;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("Custom knowledge base ownership, import and Agent visibility")
class KnowledgeBaseServiceTest {
    private JdbcTemplate jdbc;
    private KnowledgeBaseService service;

    @BeforeEach
    void setup() {
        var dataSource = new DriverManagerDataSource("jdbc:h2:mem:knowledge_" + UUID.randomUUID()
                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1", "sa", "");
        jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("CREATE TABLE ai_knowledge_base(id VARCHAR(64) PRIMARY KEY,scope VARCHAR(16),"
                + "owner_user_id BIGINT,name VARCHAR(128),description VARCHAR(1000),enabled BOOLEAN,"
                + "version BIGINT,created_at TIMESTAMP,updated_at TIMESTAMP)");
        jdbc.execute("CREATE TABLE ai_knowledge_entry(id VARCHAR(64) PRIMARY KEY,"
                + "knowledge_base_id VARCHAR(64),title VARCHAR(255),when_to_use VARCHAR(1000),"
                + "content CLOB,enabled BOOLEAN,sort_order INT,version BIGINT,created_at TIMESTAMP,updated_at TIMESTAMP)");
        jdbc.execute("CREATE TABLE ai_knowledge_base_agent(knowledge_base_id VARCHAR(64),agent_key VARCHAR(64))");
        jdbc.update("INSERT INTO ai_knowledge_base VALUES('kb_system','SYSTEM',NULL,'System guide',"
                + "'English reference',TRUE,0,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)");
        jdbc.update("INSERT INTO ai_knowledge_entry VALUES('kbe_system','kb_system','System workflow',"
                + "'When publishing','Use validate then save.',TRUE,0,0,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)");
        service = new KnowledgeBaseService(jdbc);
    }

    @Test
    void systemBaseIsReadableButNeverWritable() {
        assertThat(service.listBases(7L)).extracting(KnowledgeBaseService.BaseView::scope)
                .contains("SYSTEM");
        assertThatThrownBy(() -> service.updateBase(7L, "kb_system",
                new KnowledgeBaseService.BaseRequest("Changed", null, true, List.of())))
                .isInstanceOfSatisfying(com.easyshell.server.common.exception.BusinessException.class,
                        failure -> assertThat(failure.getCode()).isEqualTo(403));
    }

    @Test
    void ownerCanCreateEntriesAndSearchOnlyVisibleBases() {
        var base = service.createBase(7L, new KnowledgeBaseService.BaseRequest(
                "Team runbook", "Operations notes", true, List.of("operations")));
        service.createEntry(7L, base.id(), new KnowledgeBaseService.EntryRequest(
                "Host onboarding", "When adding a host", "Use addHost with an uploaded key.", true, 0));

        assertThat(service.search(7L, "operations", "uploaded key", null, 5))
                .extracting(KnowledgeBaseService.SearchHit::title)
                .contains("Host onboarding");
        assertThat(service.search(7L, "security", "uploaded key", null, 5)).isEmpty();
        assertThat(service.search(7L, "operations", "workflow", null, 5))
                .extracting(KnowledgeBaseService.SearchHit::knowledgeBaseName)
                .contains("System guide");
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
    void customDelimiterImportSplitsPastedMarkdownIntoEntries() {
        var base = service.createBase(7L, new KnowledgeBaseService.BaseRequest(
                "Imported", null, true, List.of()));
        var created = service.importEntries(7L, base.id(), new KnowledgeBaseService.ImportRequest(
                "## Host\nUse addHost.\n## Cluster\nUse requestAddClusterMembers.", "##", "Imported reference"));

        assertThat(created).extracting(KnowledgeBaseService.EntryView::title)
                .containsExactly("Host", "Cluster");
        assertThat(created).extracting(KnowledgeBaseService.EntryView::content)
                .containsExactly("Use addHost.", "Use requestAddClusterMembers.");
    }
}
