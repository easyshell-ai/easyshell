package com.easyshell.server.ai.repository;

import com.easyshell.server.ai.config.AgenticConfigService;
import com.easyshell.server.ai.memory.PinExperienceTool;
import com.easyshell.server.ai.memory.PinnedExperienceService;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.support.TemplateH2Database;
import org.junit.jupiter.api.Test;
import org.springframework.ai.support.ToolCallbacks;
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
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

@DataJpaTest(properties = "spring.jpa.hibernate.ddl-auto=none")
@ActiveProfiles("test")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
class AiChatSessionScopeRepositoryTest {
    @Autowired AiChatSessionRepository sessions;
    @Autowired AiSessionSummaryRepository summaries;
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

    @Test
    void pinsAreOwnedPrivateAndDoNotReplaceOrdinarySessionSummaries() {
        session("source", 7L, null);
        session("foreign", 8L, null);
        session("child", 7L, "source");
        session("short", 7L, null);
        session("already-summarized", 7L, null);
        jdbc.update("UPDATE ai_chat_session SET message_count=4 WHERE id IN ('source','foreign','child','already-summarized')");
        jdbc.update("UPDATE ai_chat_session SET summary_generated=TRUE WHERE id='already-summarized'");
        var config = mock(AgenticConfigService.class);
        when(config.getBoolean("ai.memory.enabled", true)).thenReturn(true);
        var pinned = new PinnedExperienceService(jdbc, summaries, mock(LiteUserAccess.class), config, new SensitiveDataFilter());
        var tool = new PinExperienceTool(pinned, 7L, "source");
        String lesson = "Compare the baseline before changing a setting.";
        var callback = ToolCallbacks.from(tool)[0];

        assertThat(callback.call("{\"content\":\"" + lesson + "\"}")).contains("Pinned private experience");
        assertThat(callback.call("{\"content\":\"" + lesson + "\"}")).contains("Pinned private experience");
        var own = summaries.findTop8ByUserIdAndPinnedAtIsNotNullOrderByPinnedAtDescIdDesc(7L);
        assertThat(own).singleElement().satisfies(row -> {
            assertThat(row.getOriginSessionId()).isEqualTo("source");
            assertThat(row.getSummary()).isEqualTo(lesson);
            assertThat(row.getEmbeddingId()).isNull();
        });
        assertThat(pinned.recentContext(7L)).contains(lesson);
        assertThat(pinned.recentContext(8L)).isEmpty();
        assertThat(sessions.findExperienceCandidatesAfter(7L, 3, "", PageRequest.of(0, 1))).containsExactly("source");
        assertThat(sessions.findExperienceCandidatesAfter(7L, 3, "source", PageRequest.of(0, 1))).isEmpty();
        Long id = own.get(0).getId();
        assertThatThrownBy(() -> pinned.setPinned(8L, id, false)).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> pinned.capture(7L, "foreign", "other")).isInstanceOf(BusinessException.class);
        assertThat(pinned.setPinned(7L, id, false).getPinnedAt()).isNull();
        assertThat(pinned.recentContext(7L)).isEmpty();
    }
}
