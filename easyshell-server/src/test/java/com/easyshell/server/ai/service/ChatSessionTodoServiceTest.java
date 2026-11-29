package com.easyshell.server.ai.service;

import com.easyshell.server.ai.security.AiSessionAccess;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class ChatSessionTodoServiceTest {
    private ChatSessionTodoService todos;

    @BeforeEach void setup() {
        var source = new DriverManagerDataSource("jdbc:h2:mem:session-todo-" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        var jdbc = new JdbcTemplate(source);
        db.support.ChatSessionTodoSchema.DDL.forEach(jdbc::execute);
        todos = new ChatSessionTodoService(jdbc, mock(AiSessionAccess.class),
                new DataSourceTransactionManager(source));
    }

    @Test void theSessionChecklistIsReplacedAtomicallyAndKeepsOrder() {
        var saved = todos.replace("s1", 1L, List.of(
                new ChatSessionTodoService.Item("inspect hosts", "in_progress"),
                new ChatSessionTodoService.Item("verify backup", "completed")));
        assertThat(saved).extracting(ChatSessionTodoService.TodoView::text)
                .containsExactly("inspect hosts", "verify backup");
        assertThat(saved).extracting(ChatSessionTodoService.TodoView::state)
                .containsExactly("IN_PROGRESS", "COMPLETED");

        var replaced = todos.replace("s1", 1L, List.of(new ChatSessionTodoService.Item("one step", "pending")));
        assertThat(replaced).hasSize(1);
        assertThat(replaced.get(0).text()).isEqualTo("one step");

        assertThat(todos.replace("s1", 1L, List.of())).isEmpty();
        assertThat(todos.list("s1", 1L)).isEmpty();
    }
}
