package com.easyshell.server.ai.service;

import com.easyshell.server.ai.context.AiMessageContextService;
import com.easyshell.server.ai.context.AiMessageContextRepository;
import com.easyshell.server.ai.context.SessionMutationLease;
import com.easyshell.server.ai.attachment.AttachmentService;
import com.easyshell.server.ai.evidence.ChatEvidence;
import com.easyshell.server.ai.model.entity.AiChatMessage;
import com.easyshell.server.ai.repository.AiChatMessageRepository;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.support.TemplateH2Database;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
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

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Use real window queries and a repository that only hydrates the requested identifiers. */
class AiChatMessagePaginationTest {

    private final Map<Class<?>, Object> dependencies = new HashMap<>();
    private AiChatService service;
    private JdbcTemplate jdbc;
    private final Map<Long, AiChatMessage> bodies = new HashMap<>();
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
        chatRuns = depend(AiChatRuns.class);
        var access = mock(AiSessionAccess.class);
        ReflectionTestUtils.setField(service, "sessionAccess", access);
        when(access.requireReadable(anyString(), any())).thenReturn(null);
        var db = new DriverManagerDataSource(TemplateH2Database.newUrl(";MODE=MySQL;DATABASE_TO_LOWER=TRUE"), "sa", "");
        jdbc = new JdbcTemplate(db);
        var repository = mock(AiChatMessageRepository.class);
        when(repository.findAllById(any())).thenAnswer(call -> {
            List<Long> ids = call.getArgument(0);
            assertThat(ids).hasSizeLessThanOrEqualTo(200);
            return ids.stream().map(bodies::get).toList();
        });
        var contexts = new AiMessageContextService(null, repository, access, new AiMessageContextRepository(jdbc),
                new SessionMutationLease(), null, mock(AttachmentService.class), new DataSourceTransactionManager(db));
        ReflectionTestUtils.setField(service, "messageContexts", contexts);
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
        insert(rows);
    }

    private void insert(List<AiMessageContextService.ContextMessage> rows) {
        jdbc.batchUpdate("INSERT INTO ai_chat_message(id,session_id,role,content,created_at) VALUES(?,'s',?,?,?)",
                rows, 100, (ps, row) -> {
                    var message = new AiChatMessage();
                    message.setId(row.getId());
                    message.setRole(row.getRole());
                    message.setSessionId("s");
                    message.setContent(row.getContent());
                    bodies.put(row.getId(), message);
                    ps.setLong(1, row.getId());
                    ps.setString(2, row.getRole());
                    ps.setString(3, row.getContent());
                    ps.setObject(4, row.getCreatedAt() == null ? null : java.time.OffsetDateTime.parse(row.getCreatedAt()).toLocalDateTime());
                });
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
        insert(List.of(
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

    @Test void unknownCursorOrStaleRevisionRequiresAContextRefresh() {
        views(5);
        assertThatThrownBy(() -> service.getSessionMessagesPage("s", 999L, 2, 1L))
                .isInstanceOfSatisfying(BusinessException.class, error -> assertThat(error.getCode()).isEqualTo(409));
        assertThatThrownBy(() -> service.getSessionMessagesPage("s", 4L, 2, 1L, 1L))
                .isInstanceOfSatisfying(BusinessException.class, error -> assertThat(error.getCode()).isEqualTo(409));
    }

    @Test void emptyHistoryReturnsAnEmptyPage() {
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

    @Test void onlyConfirmedUnambiguousModelsFollowTheirOwnAnswerAcrossPages() {
        jdbc.update("INSERT INTO ai_chat_session(id,user_id,title,provider,message_count) VALUES('s',1,'ops','default',4)");
        views(4);
        jdbc.update("INSERT INTO ai_chat_turn(id,session_id,user_id,status) VALUES('t','s',1,'COMPLETED')");
        jdbc.update("""
                INSERT INTO ai_chat_run_attempt(run_id,turn_id,session_id,attempt_no,status,assistant_message_id)
                VALUES('start','t','s',1,'SUSPENDED',2),('resume','t','s',2,'COMPLETED',4)
                """);
        for (String id : List.of("first", "second", "conflict")) {
            boolean initial = id.equals("first");
            jdbc.update("""
                    INSERT INTO ai_chat_actual_usage(invocation_id,session_id,provider,model,started_at,outcome)
                    VALUES(?,'s','gateway',?,NOW(),'UNKNOWN')
                    """, id, "model-" + id);
            jdbc.update("""
                    INSERT INTO ai_chat_request_evidence(invocation_id,session_id,actor_id,run_id,turn_id,
                        attempt_no,iteration_no,retry_no,snapshot_json,snapshot_sha256)
                    VALUES(?,'s',1,?,'t',?,?,0,'{}',?)
                    """, id, initial ? "start" : "resume", initial ? 1 : 2, id.equals("conflict") ? 2 : 1, "0".repeat(64));
        }
        jdbc.update("UPDATE ai_chat_request_evidence SET response_received=TRUE WHERE invocation_id='first'");
        assertThat(service.recoverySnapshot("s", 1L, 2).messages()).extracting(AiChatMessageVO::getActualModel)
                .containsExactly(null, null);
        assertThat(service.getSessionMessagesPage("s", 3L, 2, 1L).getItems()).extracting(AiChatMessageVO::getActualModel)
                .containsExactly(null, "model-first");
        jdbc.update("UPDATE ai_chat_request_evidence SET response_received=TRUE WHERE invocation_id='second'");
        assertThat(service.recoverySnapshot("s", 1L, 4).messages()).extracting(AiChatMessageVO::getActualModel)
                .containsExactly(null, "model-first", null, "model-second");
        jdbc.update("UPDATE ai_chat_request_evidence SET response_received=TRUE WHERE invocation_id='conflict'");
        assertThat(service.recoverySnapshot("s", 1L, 4).messages()).extracting(AiChatMessageVO::getActualModel)
                .containsExactly(null, "model-first", null, null);
        jdbc.update("""
                INSERT INTO ai_chat_run_attempt(run_id,turn_id,session_id,attempt_no,status,assistant_message_id)
                VALUES('duplicate','t','s',3,'COMPLETED',2)
                """);
        assertThat(service.getSessionMessagesPage("s", 3L, 2, 1L).getItems()).extracting(AiChatMessageVO::getActualModel)
                .containsExactly(null, null);
    }

    @Test void sealedSteersShareOnlyTheirOwnConfirmedRunModelBeforeAndAfterFinalization() {
        jdbc.update("INSERT INTO ai_chat_session(id,user_id,title,provider,message_count) VALUES('s',1,'chat','default',6)");
        views(6);
        jdbc.update("INSERT INTO ai_chat_turn(id,session_id,user_id,status) VALUES('t','s',1,'RUNNING')");
        jdbc.update("""
                INSERT INTO ai_chat_run_attempt(run_id,turn_id,session_id,attempt_no,status)
                VALUES('r','t','s',1,'RUNNING')
                """);
        jdbc.update("""
                INSERT INTO ai_chat_actual_usage(invocation_id,session_id,provider,model,started_at,outcome)
                VALUES('call','s','gateway','worker',NOW(),'UNKNOWN')
                """);
        jdbc.update("""
                INSERT INTO ai_chat_request_evidence(invocation_id,session_id,actor_id,run_id,turn_id,
                    attempt_no,iteration_no,retry_no,snapshot_json,snapshot_sha256)
                VALUES('call','s',1,'r','t',1,1,0,'{}',?)
                """, "0".repeat(64));
        var evidence = new ChatEvidence(jdbc, null, null, null, null, null, null, null, null);
        for (long id : List.of(2L, 4L)) {
            jdbc.update("""
                    INSERT INTO ai_chat_evidence_ref(session_id,run_id,user_id,kind,card_json)
                    VALUES('s','r',1,'TRACE','{}'),('s','r',1,'SITE','{}')
                    """);
            evidence.bind("s", "r", id, true);
        }
        assertThat(service.getSessionMessagesPage("s", 3L, 2, 1L).getItems()).extracting(AiChatMessageVO::getActualModel)
                .containsExactly(null, null);
        jdbc.update("UPDATE ai_chat_request_evidence SET response_received=TRUE WHERE invocation_id='call'");
        assertThat(service.getSessionMessagesPage("s", 3L, 2, 1L).getItems()).extracting(AiChatMessageVO::getActualModel)
                .containsExactly(null, "worker");
        jdbc.update("UPDATE ai_chat_run_attempt SET assistant_message_id=6,status='COMPLETED' WHERE run_id='r'");
        jdbc.update("""
                INSERT INTO ai_chat_evidence_ref(session_id,run_id,turn_id,user_id,message_id,kind,card_json,answer_final)
                VALUES('s','r','t',1,6,'TRACE','{}',TRUE),('other','foreign','t',1,2,'TRACE','{}',TRUE)
                """);
        assertThat(service.recoverySnapshot("s", 1L, 6).messages()).extracting(AiChatMessageVO::getActualModel)
                .containsExactly(null, "worker", null, "worker", null, "worker");
        jdbc.update("""
                INSERT INTO ai_chat_evidence_ref(session_id,run_id,turn_id,user_id,message_id,kind,card_json,answer_final)
                VALUES('s','r','t',2,2,'TRACE','{}',TRUE),('s','r','other',1,4,'TRACE','{}',TRUE),
                      ('s','orphan','t',1,6,'TRACE','{}',TRUE)
                """);
        assertThat(service.recoverySnapshot("s", 1L, 6).messages()).extracting(AiChatMessageVO::getActualModel)
                .containsExactly(null, null, null, null, null, null);
    }

    @Test void recoverySortsBeforeTakingTheNewestPage() {
        insert(List.of(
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
