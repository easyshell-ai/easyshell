package com.easyshell.server.ai.repository;

import com.easyshell.server.support.TemplateH2Database;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.data.domain.PageRequest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

@DataJpaTest(properties = "spring.jpa.hibernate.ddl-auto=none")
@ActiveProfiles("test")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
class AiChatSessionScopeRepositoryTest {
    @Autowired AiChatSessionRepository sessions;
    @Autowired JdbcTemplate jdbc;

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        String url = TemplateH2Database.newUrl(";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
        registry.add("spring.datasource.url", () -> url);
    }

    @Test
    void retrievesOnlyUnvisitedActiveChildrenOfTheOwnerAndHonorsTheLimit() {
        session("aa-cycle", 7L, "root");
        session("bb-live", 7L, "root");
        session("cc-live", 7L, "root");
        session("dd-foreign", 8L, "root");
        session("ee-archived", 7L, "root");
        session("ff-unrelated", 7L, "other-root");
        jdbc.update("UPDATE ai_chat_session SET archived_at=CURRENT_TIMESTAMP WHERE id='ee-archived'");

        var seen = Set.of("root", "aa-cycle");
        assertThat(sessions.findActiveChildIds(7L, List.of("root"), seen, PageRequest.of(0, 10)))
                .containsExactly("bb-live", "cc-live");
        assertThat(sessions.findActiveChildIds(7L, List.of("root"), seen, PageRequest.of(0, 1)))
                .containsExactly("bb-live");
    }

    private void session(String id, long owner, String parent) {
        jdbc.update("INSERT INTO ai_chat_session(id,user_id,title,message_count,parent_session_id) VALUES(?,?,?,0,?)",
                id, owner, id, parent);
    }
}
