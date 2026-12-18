package com.easyshell.server.ai.service;

import com.easyshell.server.ai.context.AiMessageContextService;
import com.easyshell.server.ai.context.ChatContextCompactionService;
import com.easyshell.server.ai.model.vo.AiChatMessagePageVO;
import com.easyshell.server.ai.model.vo.AiChatMessageVO;
import com.easyshell.server.ai.security.AiSessionAccess;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** History paging and bounded recovery, independent of the storage used for active context. */
class AiChatMessagePaginationTest {

    private final Map<Class<?>, Object> dependencies = new HashMap<>();
    private AiChatService service;
    private AiMessageContextService messageContexts;
    private AiChatRuns chatRuns;

    @BeforeEach
    void setUp() throws Exception {
        var constructor = AiChatService.class.getDeclaredConstructors()[0];
        Object[] args = new Object[constructor.getParameterCount()];
        for (int i = 0; i < args.length; i++) {
            Class<?> type = constructor.getParameterTypes()[i];
            args[i] = dependencies.computeIfAbsent(type, ignored -> mock(type));
        }
        service = (AiChatService) constructor.newInstance(args);
        when(depend(ChatBusinessProjection.class).read("s")).thenReturn(ChatBusinessProjection.View.NONE);
        messageContexts = depend(AiMessageContextService.class);
        chatRuns = depend(AiChatRuns.class);
        var access = mock(AiSessionAccess.class);
        ReflectionTestUtils.setField(service, "sessionAccess", access);
        when(access.requireReadable(anyString(), any())).thenReturn(null);
    }

    private <T> T depend(Class<T> type) { return type.cast(dependencies.get(type)); }

    private void views(int count) {
        List<AiMessageContextService.ContextMessage> rows = new ArrayList<>();
        for (int i = 1; i <= count; i++) {
            var row = new AiMessageContextService.ContextMessage("s");
            row.setId((long) i);
            row.setSessionId("s");
            row.setRole(i % 2 == 1 ? "user" : "assistant");
            row.setContent("message-" + i);
            rows.add(row);
        }
        when(messageContexts.activeMessageViews("s", 1L)).thenReturn(rows);
    }

    private static AiMessageContextService.ContextMessage view(long id, String role, String createdAt) {
        var row = new AiMessageContextService.ContextMessage("s");
        row.setId(id);
        row.setSessionId("s");
        row.setRole(role);
        row.setContent("inherited-" + id);
        row.setCreatedAt(createdAt);
        return row;
    }

    @Test void newestPageReturnsLastItemsAndAnOlderCursor() {
        views(120);

        AiChatMessagePageVO page = service.getSessionMessagesPage("s", null, 50, 1L);

        assertThat(page.getItems()).hasSize(50);
        assertThat(page.getItems().get(0).getId()).isEqualTo(71L);
        assertThat(page.getItems().get(49).getId()).isEqualTo(120L);
        assertThat(page.isHasMore()).isTrue();
        assertThat(page.getNextBeforeId()).isEqualTo(71L);
    }

    @Test void beforeIdReturnsTheImmediatelyOlderPage() {
        views(120);

        AiChatMessagePageVO page = service.getSessionMessagesPage("s", 71L, 50, 1L);

        assertThat(page.getItems()).extracting(AiChatMessageVO::getId)
                .containsExactlyElementsOf(java.util.stream.LongStream.rangeClosed(21, 70)
                        .boxed().toList());
        assertThat(page.isHasMore()).isTrue();
        assertThat(page.getNextBeforeId()).isEqualTo(21L);

        AiChatMessagePageVO oldest = service.getSessionMessagesPage("s", 21L, 50, 1L);
        assertThat(oldest.getItems()).extracting(AiChatMessageVO::getId)
                .containsExactlyElementsOf(java.util.stream.LongStream.rangeClosed(1, 20)
                        .boxed().toList());
        assertThat(oldest.isHasMore()).isFalse();
        assertThat(oldest.getNextBeforeId()).isNull();
    }

    @Test void beforeIdOlderThanEverythingReturnsAnEmptyPage() {
        views(5);

        AiChatMessagePageVO page = service.getSessionMessagesPage("s", 1L, 50, 1L);

        assertThat(page.getItems()).isEmpty();
        assertThat(page.isHasMore()).isFalse();
        assertThat(page.getNextBeforeId()).isNull();
    }

    @Test void inheritedNonMonotonicIdsPageByCursorIdentityNotNumericOrder() {
        when(messageContexts.activeMessageViews("s", 1L)).thenReturn(List.of(
                view(100L, "user", "2026-01-01T00:00:01Z"),
                view(2L, "assistant", "2026-01-01T00:00:02Z"),
                view(50L, "user", "2026-01-01T00:00:03Z")));

        AiChatMessagePageVO newest = service.getSessionMessagesPage("s", null, 2, 1L);

        assertThat(newest.getItems()).extracting(AiChatMessageVO::getId)
                .containsExactly(2L, 50L);
        assertThat(newest.isHasMore()).isTrue();
        assertThat(newest.getNextBeforeId()).isEqualTo(2L);

        AiChatMessagePageVO older = service.getSessionMessagesPage("s", 2L, 2, 1L);

        assertThat(older.getItems()).extracting(AiChatMessageVO::getId).containsExactly(100L);
        assertThat(older.isHasMore()).isFalse();
        assertThat(older.getNextBeforeId()).isNull();
    }

    @Test void unknownCursorReturnsAnEmptyPageInsteadOfGuessingByNumericId() {
        views(5);

        AiChatMessagePageVO page = service.getSessionMessagesPage("s", 999L, 2, 1L);

        assertThat(page.getItems()).isEmpty();
        assertThat(page.isHasMore()).isFalse();
        assertThat(page.getNextBeforeId()).isNull();
    }

    @Test void emptyHistoryReturnsAnEmptyPage() {
        when(messageContexts.activeMessageViews("s", 1L)).thenReturn(List.of());

        AiChatMessagePageVO page = service.getSessionMessagesPage("s", null, 50, 1L);

        assertThat(page.getItems()).isEmpty();
        assertThat(page.isHasMore()).isFalse();
        assertThat(page.getNextBeforeId()).isNull();
    }

    @Test void limitIsClampedToOneAndTwoHundred() {
        views(250);

        assertThat(service.getSessionMessagesPage("s", null, 0, 1L).getItems()).hasSize(1);
        assertThat(service.getSessionMessagesPage("s", null, 9999, 1L).getItems()).hasSize(200);
    }

    @Test void recoveryReturnsOnlyTheNewestPageAndHasMoreFlag() {
        views(120);
        var ops = com.easyshell.server.ai.model.vo.AiChatSessionVO.OpsSession.CONFIGURATION;
        when(depend(ChatBusinessProjection.class).read("s")).thenReturn(new ChatBusinessProjection.View(ops, false));
        when(chatRuns.latest("s")).thenReturn(null);

        AiChatService.RecoverySnapshot recovery = service.recoverySnapshot("s", 1L, 50);

        assertThat(recovery.messages()).hasSize(50);
        assertThat(recovery.opsSession()).isEqualTo(ops);
        assertThat(recovery.messages().get(0).getId()).isEqualTo(71L);
        assertThat(recovery.hasMoreMessages()).isTrue();
        assertThat(recovery.responseSource()).isEqualTo("NONE");
    }

    @Test void recoverySortsBeforeTakingTheNewestPage() {
        when(messageContexts.activeMessageViews("s", 1L)).thenReturn(List.of(
                view(50L, "user", "2026-01-01T00:00:03Z"),
                view(100L, "assistant", "2026-01-01T00:00:01Z"),
                view(2L, "user", "2026-01-01T00:00:02Z")));
        when(chatRuns.latest("s")).thenReturn(null);

        AiChatService.RecoverySnapshot recovery = service.recoverySnapshot("s", 1L, 2);

        assertThat(recovery.messages()).extracting(AiChatMessageVO::getId)
                .containsExactly(2L, 50L);
        assertThat(recovery.hasMoreMessages()).isTrue();
    }

    @Test void recoveryLimitIsClampedAndFitsAllHistoryWhenSmall() {
        views(5);
        when(chatRuns.latest("s")).thenReturn(null);

        assertThat(service.recoverySnapshot("s", 1L, 1).messages()).hasSize(1);
        var all = service.recoverySnapshot("s", 1L, 200);
        assertThat(all.messages()).hasSize(5);
        assertThat(all.hasMoreMessages()).isFalse();
    }

    @Test void recoveryStillResolvesAssistantMessageOutsideTheReturnedPage() {
        views(120);
        var run = new AiChatRuns.Snapshot("run", "s", "RUNNING", 1, 0,
                "", false, List.of(), "PERSISTENT", 6L);
        when(chatRuns.latest("s")).thenReturn(run);
        when(messageContexts.mayRecoverTerminalRun("s", 6L, 1L)).thenReturn(true);

        AiChatService.RecoverySnapshot recovery = service.recoverySnapshot("s", 1L, 10);

        assertThat(recovery.messages()).extracting(AiChatMessageVO::getId)
                .containsExactlyElementsOf(java.util.stream.LongStream.rangeClosed(111, 120)
                        .boxed().toList());
        assertThat(recovery.assistantMessageId()).isEqualTo(6L);
        assertThat(recovery.responseSource()).isEqualTo("MESSAGE");
        assertThat(recovery.hasMoreMessages()).isTrue();
    }

    @Test void recoveryCompatibilityOverloadUsesDefaultHundred() {
        views(150);
        when(chatRuns.latest("s")).thenReturn(null);

        AiChatService.RecoverySnapshot recovery = service.recoverySnapshot("s", 1L);

        assertThat(recovery.messages()).hasSize(100);
        assertThat(recovery.messages().get(0).getId()).isEqualTo(51L);
        assertThat(recovery.hasMoreMessages()).isTrue();
    }
}
