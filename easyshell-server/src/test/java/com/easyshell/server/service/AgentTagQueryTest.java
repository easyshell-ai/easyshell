package com.easyshell.server.service;

import com.easyshell.server.model.entity.AgentTag;
import com.easyshell.server.model.vo.TagVO;
import com.easyshell.server.repository.AgentTagRepository;
import com.easyshell.server.repository.TagRepository;
import com.easyshell.server.service.impl.TagServiceImpl;
import com.easyshell.server.support.MigratedH2TestSupport;
import jakarta.persistence.EntityManagerFactory;
import org.hibernate.SessionFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@DataJpaTest(showSql = false, properties = "spring.jpa.properties.hibernate.generate_statistics=true")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ActiveProfiles("test")
class AgentTagQueryTest extends MigratedH2TestSupport {
    @Autowired JdbcTemplate db;
    @Autowired TagRepository tags;
    @Autowired AgentTagRepository links;
    @Autowired EntityManagerFactory factory;

    @Test
    void preservesLinkOrderSkipsMissingTagsAndCountsOnlySelectedTagsAcrossTheFleet() {
        db.update("INSERT INTO tag(id,name,color) VALUES(2,'shared',NULL),(7,'local','#123456'),(9,'other',NULL)");
        db.update("""
                INSERT INTO agent_tag(agent_id,tag_id) VALUES
                ('host',7),('host',4),('host',2),('peer',2),('another',2),('peer',9)
                """);
        assertThat(tags.findWithAgentCountsByIdIn(List.of(7L, 4L, 2L)))
                .extracting(TagRepository.TagWithAgentCount::getId).containsExactlyInAnyOrder(7L, 2L);

        // Force a non-sorted link order independently of the database's index traversal.
        var orderedLinks = mock(AgentTagRepository.class);
        when(orderedLinks.findByAgentId("host")).thenReturn(List.of(link(7), link(4), link(2)));
        var service = new TagServiceImpl(tags, orderedLinks, mock(HostTagMemberships.class));
        assertThat(service.getAgentTags("host")).containsExactly(
                new TagVO(7L, "local", "#123456", 1), new TagVO(2L, "shared", null, 3));
    }

    @ParameterizedTest
    @CsvSource({"0,1", "1,2", "100,2", "500,2", "501,3", "1000,3"})
    void readsLinksOnceAndAddsOneStatementPerBatch(int size, int expectedStatements) {
        db.update("INSERT INTO tag(id,name) SELECT x, CONCAT('tag-',x) FROM SYSTEM_RANGE(1,1000)");
        db.update("INSERT INTO agent_tag(agent_id,tag_id) SELECT 'host',id FROM tag WHERE id <= ?", size);
        var service = new TagServiceImpl(tags, links, mock(HostTagMemberships.class));
        var statistics = factory.unwrap(SessionFactory.class).getStatistics();
        statistics.clear();

        var result = service.getAgentTags("host");

        assertThat(statistics.getPrepareStatementCount()).isEqualTo(expectedStatements);
        assertThat(result).hasSize(size).extracting(TagVO::getId).doesNotHaveDuplicates();
        assertThat(result).allSatisfy(tag -> assertThat(tag.getAgentCount()).isOne());
    }

    private static AgentTag link(long tagId) {
        var link = new AgentTag();
        link.setAgentId("host");
        link.setTagId(tagId);
        return link;
    }
}
