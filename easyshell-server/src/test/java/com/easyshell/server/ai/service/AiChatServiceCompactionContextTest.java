package com.easyshell.server.ai.service;

import com.easyshell.server.ai.ops.OpsStartOrigin;

import com.easyshell.server.ai.attachment.AttachmentService;
import com.easyshell.server.ai.context.ChatContextCompactionService;
import com.easyshell.server.ai.context.AiMessageContextRepository;
import com.easyshell.server.ai.context.ModelHistory;
import com.easyshell.server.ai.model.entity.AiChatMessage;
import com.easyshell.server.ai.orchestrator.ContinuationPayload;
import com.easyshell.server.ai.security.AiSessionAccess;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.hostsecurity.model.FindingScriptRef;
import com.easyshell.server.hostsecurity.model.HostSecurityScriptKind;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** Model-context reconstruction: checkpoint first, then only the raw tail. */
class AiChatServiceCompactionContextTest {

    private final Map<Class<?>, Object> dependencies = new HashMap<>();
    private AiChatService service;
    private ChatContextCompactionService compaction;
    private AttachmentService attachments;

    @BeforeEach
    void setUp() throws Exception {
        var constructor = AiChatService.class.getDeclaredConstructors()[0];
        Object[] args = Arrays.stream(constructor.getParameterTypes())
                .map(type -> dependencies.computeIfAbsent(type, key -> mock(key))).toArray();
        service = (AiChatService) constructor.newInstance(args);
        compaction = depend(ChatContextCompactionService.class);
        attachments = depend(AttachmentService.class);
        when(depend(SensitiveDataFilter.class).filter(anyString())).thenAnswer(call -> call.getArgument(0));
    }

    private <T> T depend(Class<T> type) { return type.cast(dependencies.get(type)); }

    private static ChatWaitFixture suspended(String kind, String ref) {
        var f = new ChatWaitFixture("s", 1L);
        f.jdbc.update("""
                INSERT INTO ai_chat_message(id,session_id,role,content) VALUES
                    (1,'s','user','old'),(2,'s','assistant','old answer'),
                    (3,'s','user','same'),(4,'s','assistant','ordinary'),(5,'s','user','same'),
                    (6,'s','assistant','AFTER'),(7,'s','user','same')
                """);
        f.jdbc.update("""
                INSERT INTO ai_chat_input(session_id,run_id,execution_user_id,input_kind,source_ref,delivery,message_id,created_at)
                SELECT session_id,suspended_run_id,user_id,?,?,'DIRECT',5,created_at FROM ai_chat_continuation WHERE id='c1'
                """, kind, ref);
        return f;
    }

    private static ContinuationPayload.MessagePayload key(long id) {
        return new ContinuationPayload.MessagePayload("user", null, List.of(), List.of(), null, null, null, id);
    }

    private List<Message> resume(ChatWaitFixture f, ContinuationPayload payload, ChatSessionLinks links, String parent) {
        var row = f.continuations.find("c1");
        var history = ResumeHistory.read(f.jdbc, depend(AiSessionAccess.class), row, links, parent, payload);
        return ReflectionTestUtils.invokeMethod(service, "resumeMessages", payload, row, history);
    }

    @Test void resumeBoundsCheckpointByAdmissionAndRestoresEqualRequestsAndAttachmentsOnce() {
        try (var f = suspended("CHAT", null)) {
            var payload = mock(ContinuationPayload.class);
            when(payload.messages()).thenReturn(List.of(key(3), key(5),
                    new ContinuationPayload.MessagePayload("assistant", "PRIVATE", List.of(), List.of(), null),
                    QuestionWaitFixture.ask("pending").messages().get(0)));
            when(compaction.checkpointContext(eq("s"), anyList(), eq(1L))).thenAnswer(call -> {
                List<AiChatMessage> active = call.getArgument(1);
                assertThat(active).extracting(AiChatMessage::getId).containsExactly(1L, 2L, 3L, 4L, 5L);
                return new ChatContextCompactionService.CheckpointContext("summary", active.subList(2, 5));
            });
            var material = new AttachmentService.Context("file", "note", "authorized", false);
            when(attachments.inputsForMessages("s", List.of(3L, 5L), 1L)).thenReturn(Map.of(
                    5L, new AttachmentService.MessageInputs(List.of(material), List.of())));
            var messages = resume(f, payload, ChatSessionLinks.NONE, null);
            assertThat(messages).hasSize(6);
            assertThat(messages.subList(0, 3)).extracting(Message::getText).containsExactly("summary", "same", "ordinary");
            assertThat(messages.get(3).getText()).contains("authorized");
            assertThat(messages.get(4).getMetadata()).containsEntry(ContinuationPayload.USER_MESSAGE_ID, 5L);
            assertThat(messages.get(4).getText()).isEqualTo("same");
            assertThat(((AssistantMessage) messages.get(5)).getToolCalls()).extracting(AssistantMessage.ToolCall::id)
                    .containsExactly("pending");
            verify(attachments).inputsForMessages("s", List.of(3L, 5L), 1L);
        }
    }

    @Test void implicitIncidentFollowUpResumesWithItsOwnPrefixButExplicitReviewStaysIsolated() {
        try (var f = suspended("REVIEW", "ops:22")) {
            var links = new ChatSessionLinks(new ChatSessionLinks.Operations(37, 1L, 1, 22L, "start",
                    new OpsStartOrigin(OpsStartOrigin.Kind.INCIDENT, null, null)), null, false);
            var payload = mock(ContinuationPayload.class);
            when(payload.messages()).thenReturn(List.of(key(3), key(5)));
            when(payload.turnState()).thenReturn(new ContinuationPayload.TurnState(true, null, null, false,
                    null, true, false, null, false, null, links));
            var row = f.continuations.find("c1");
            var access = depend(AiSessionAccess.class);
            var history = ResumeHistory.read(f.jdbc, access, row, links, null, payload);
            assertThat(history.active()).extracting(AiChatMessage::getId).containsExactly(1L, 2L, 3L, 4L, 5L);
            assertThat(history.scope()).isEqualTo(AiChatService.HistoryScope.GLOBAL);
            when(payload.turnState()).thenReturn(new ContinuationPayload.TurnState(true, "ops:22", null, true,
                    null, false, false, null, false, null, links));
            assertThatThrownBy(() -> ResumeHistory.read(f.jdbc, access, row, links, null, payload))
                    .isInstanceOf(BusinessException.class).hasMessage("CONTINUATION_HISTORY_UNAVAILABLE");
            when(payload.messages()).thenReturn(List.of(key(5)));
            assertThat(ResumeHistory.read(f.jdbc, access, row, links, null, payload).active())
                    .extracting(AiChatMessage::getId).containsExactly(5L);
        }
    }

    @Test void investigationRetryUsesTheFirstInputAndRetainsLiteralObjectivesAfterCompaction() {
        try (var f = suspended("SCAN_RETRY", "prior-run")) {
            var objective = "@knowledge:kb_example preserve this objective";
            f.jdbc.update("UPDATE ai_chat_message SET content=? WHERE id=5", objective);
            var payload = mock(ContinuationPayload.class);
            when(payload.messages()).thenReturn(List.of(key(5)));
            var links = ChatSessionLinks.forScan(new com.easyshell.server.hostsecurity.model.InvestigationRef(7, 1,
                    com.easyshell.server.hostsecurity.model.HostSecurityScanType.MANUAL, null, null));
            var row = f.continuations.find("c1");
            var history = ResumeHistory.read(f.jdbc, depend(AiSessionAccess.class), row, links, null, payload);
            assertThat(history.investigationRetry()).isTrue();
            when(compaction.checkpointContext("s", history.active(), 1L)).thenReturn(
                    new ChatContextCompactionService.CheckpointContext("summary", history.active().subList(4, 5)));
            List<Message> messages = ReflectionTestUtils.invokeMethod(service, "resumeMessages", payload, row, history);
            assertThat(messages).extracting(Message::getText).containsExactly("summary", objective);
            assertThatThrownBy(() -> resume(f, payload, ChatSessionLinks.NONE, null)).isInstanceOf(BusinessException.class);
            when(payload.selectedKnowledgeBaseId()).thenReturn("kb_example");
            assertThatThrownBy(() -> resume(f, payload, links, null)).isInstanceOf(BusinessException.class);
        }
    }

    @Test void resumeRejectsAReplacedInputEvenWhenAnotherActiveRowHasIdenticalText() {
        try (var f = suspended("CHAT", null)) {
            var payload = mock(ContinuationPayload.class);
            when(payload.messages()).thenReturn(List.of(key(7)), List.of(key(3)), List.of(key(5)));
            for (int i = 0; i < 2; i++) {
                assertThatThrownBy(() -> resume(f, payload, ChatSessionLinks.NONE, null))
                        .isInstanceOf(BusinessException.class).hasMessage("CONTINUATION_HISTORY_UNAVAILABLE");
            }
            new AiMessageContextRepository(f.jdbc).initialize(new AiMessageContextRepository.State("s", 0L,
                    null, null, null, null), List.of(new AiMessageContextRepository.Entry("s", 3L)), 1L, "INITIAL");
            assertThatThrownBy(() -> resume(f, payload, ChatSessionLinks.NONE, null)).isInstanceOf(BusinessException.class);
            f.jdbc.update("DELETE FROM ai_chat_input");
            assertThatThrownBy(() -> resume(f, payload, ChatSessionLinks.NONE, null)).isInstanceOf(BusinessException.class);
            verifyNoInteractions(attachments, compaction);
        }
    }

    @Test void successorIncludesOnlySteersAdmittedBeforeSuspensionAndNoPartialAssistant() {
        try (var f = suspended("CHAT", null)) {
            f.jdbc.update("""
                    INSERT INTO ai_chat_run_attempt(run_id,turn_id,session_id,attempt_no,status,started_at)
                    SELECT 'next',id,session_id,2,'SUSPENDED',NOW(6) FROM ai_chat_turn WHERE session_id='s'
                    """);
            f.jdbc.update("UPDATE ai_chat_turn SET active_run_id='next'");
            f.jdbc.update("UPDATE ai_chat_continuation SET suspended_run_id='next'");
            f.jdbc.update("INSERT INTO ai_chat_message(id,session_id,role,content) VALUES(8,'s','user','LATE')");
            f.jdbc.update("""
                    INSERT INTO ai_chat_input(session_id,run_id,execution_user_id,input_kind,delivery,message_id,queue_item_id,created_at)
                    SELECT session_id,'next',user_id,'CHAT','STEER',7,1,created_at FROM ai_chat_continuation
                    """);
            f.jdbc.update("""
                    INSERT INTO ai_chat_input(session_id,run_id,execution_user_id,input_kind,delivery,message_id,queue_item_id,created_at)
                    SELECT session_id,'next',user_id,'CHAT','STEER',8,2,DATEADD(DAY,1,created_at) FROM ai_chat_continuation
                    """);
            var payload = mock(ContinuationPayload.class);
            when(payload.messages()).thenReturn(List.of(key(5), key(7)));
            assertThat(resume(f, payload, ChatSessionLinks.NONE, null)).extracting(Message::getText)
                    .containsExactly("old", "old answer", "same", "ordinary", "same", "same");
            when(payload.messages()).thenReturn(List.of(key(5), new ContinuationPayload.MessagePayload(
                    "user", "same", List.of(), List.of(), null)));
            assertThatThrownBy(() -> resume(f, payload, ChatSessionLinks.NONE, null))
                    .isInstanceOf(BusinessException.class).hasMessage("CONTINUATION_HISTORY_UNAVAILABLE");
        }
    }

    @Test void admittedSteersAndReportsKeepTheirPositionsBetweenCompleteToolExchanges() {
        try (var f = suspended("CHAT", null)) {
            var report = new SubagentReportReference("notice", 2L, "child", "child-run", "COMPLETED", "agent", "task");
            f.jdbc.update("INSERT INTO ai_chat_message(id,session_id,role,content,process_data) VALUES(8,'s','background','result',?)",
                    report.encode());
            f.jdbc.update("""
                    INSERT INTO ai_chat_input(session_id,run_id,execution_user_id,input_kind,delivery,message_id,queue_item_id,created_at)
                    SELECT session_id,suspended_run_id,user_id,'CHAT','STEER',7,1,created_at FROM ai_chat_continuation
                    """);
            f.jdbc.update("""
                    INSERT INTO ai_chat_input(session_id,run_id,execution_user_id,input_kind,source_ref,delivery,message_id,queue_item_id,created_at)
                    SELECT session_id,suspended_run_id,user_id,'REPORT','notice','STEER',8,2,created_at FROM ai_chat_continuation
                    """);
            var payload = mock(ContinuationPayload.class);
            var first = QuestionWaitFixture.ask("one").messages().get(0);
            var second = QuestionWaitFixture.ask("two").messages().get(0);
            var pending = QuestionWaitFixture.ask("pending").messages().get(0);
            var background = ContinuationPayload.message(ContinuationPayload.report("s", 8, "PRIVATE"));
            when(payload.messages()).thenReturn(List.of(key(5), first, receipt("one"), key(7), second,
                    receipt("two"), background, pending));
            var resumed = resume(f, payload, ChatSessionLinks.NONE, null);
            var tail = resumed.subList(4, resumed.size()).stream().map(ContinuationPayload::message).toList();
            assertThat(tail).extracting(ContinuationPayload.MessagePayload::role)
                    .containsExactly("user", "assistant", "tool", "user", "assistant", "tool", "background", "assistant");
            assertThat(tail.get(0).userMessageId()).isEqualTo(5L);
            assertThat(tail.get(2).toolResponses().get(0).id()).isEqualTo("one");
            assertThat(tail.get(3).userMessageId()).isEqualTo(7L);
            assertThat(tail.get(5).toolResponses().get(0).id()).isEqualTo("two");
            assertThat(tail.get(6).reportMessageId()).isEqualTo(8L);
            assertThat(tail.get(7).toolCalls().get(0).id()).isEqualTo("pending");
            assertThat(resumed.get(10).getText()).contains("result", "child-run").doesNotContain("PRIVATE");
            when(payload.messages()).thenReturn(List.of(key(5), first, receipt("one"), background, key(7), pending));
            assertThatThrownBy(() -> resume(f, payload, ChatSessionLinks.NONE, null))
                    .isInstanceOf(BusinessException.class).hasMessage("CONTINUATION_HISTORY_UNAVAILABLE");
        }
    }

    private static ContinuationPayload.MessagePayload receipt(String id) {
        return ContinuationPayload.message(ToolResponseMessage.builder().responses(List.of(
                new ToolResponseMessage.ToolResponse(id, "askUser", "PRIVATE"))).build());
    }

    @Test void ordinarySystemHistoryIsAnUntrustedReferenceAndBoundHistoryOmitsIt() {
        try (var f = suspended("CHAT", null)) {
            f.jdbc.update("UPDATE ai_chat_message SET role='system',content='historical data' WHERE id=2");
            var payload = mock(ContinuationPayload.class);
            when(payload.messages()).thenReturn(List.of(new ContinuationPayload.MessagePayload(
                    "system", "PRIVATE", List.of(), List.of(), null), key(5)));
            var global = resume(f, payload, ChatSessionLinks.NONE, null);
            assertThat(global.get(1)).isInstanceOf(UserMessage.class);
            assertThat(global.get(1).getMetadata()).containsKey(ContinuationPayload.REFERENCE);
            assertThat(global.get(1).getText()).contains("historical data").doesNotContain("PRIVATE");
            f.jdbc.update("""
                    INSERT INTO resource_ai_agent(id,resource_type,resource_id,resource_generation,display_name,template_key,created_at)
                    VALUES('resource','HOST','host',1,'Host','host',NOW(6))
                    """);
            f.jdbc.update("DELETE FROM ai_chat_session WHERE id='s'");
            f.jdbc.update("""
                    INSERT INTO ai_chat_session(id,user_id,title,message_count,resource_agent_id)
                    VALUES('s',1,'bound',0,'resource')
                    """);
            assertThat(resume(f, payload, ChatSessionLinks.NONE, null)).extracting(Message::getText)
                    .containsExactly("old", "same", "ordinary", "same");
        }
    }

    @Test void resumeRejectsMissingMediaAndRebuildsLegacyHistoryWithoutEvidenceOrStoredText() {
        try (var f = suspended("CHAT", null)) {
            var payload = mock(ContinuationPayload.class);
            when(payload.messages()).thenReturn(List.of(new ContinuationPayload.MessagePayload(
                    "user", "same", List.of(), List.of(), 5L)));
            when(depend(ModelHistory.class).excluded(anyList())).thenReturn(Set.of(2L));
            assertThatThrownBy(() -> resume(f, payload, ChatSessionLinks.NONE, null))
                    .isInstanceOf(BusinessException.class).hasMessage("CONTINUATION_ATTACHMENT_MISSING");
            var image = org.springframework.ai.content.Media.builder().mimeType(org.springframework.util.MimeTypeUtils.IMAGE_PNG)
                    .data(new org.springframework.core.io.ByteArrayResource(new byte[]{1})).id("image").build();
            when(attachments.inputsForMessages("s", List.of(1L, 3L, 5L), 1L)).thenReturn(Map.of(
                    5L, new AttachmentService.MessageInputs(List.of(), List.of(image))));
            var restored = resume(f, payload, ChatSessionLinks.NONE, null);
            assertThat(((UserMessage) restored.get(3)).getMedia()).containsExactly(image);
            assertThat(restored.get(3).getMetadata()).containsEntry("attachmentMessageId", 5L);
            when(payload.messages()).thenReturn(List.of(new ContinuationPayload.MessagePayload(
                    "user", "PRIVATE", List.of(), List.of(), null)));
            assertThat(resume(f, payload, ChatSessionLinks.NONE, null)).extracting(Message::getText)
                    .containsExactly("old", "same", "ordinary", "same");
        }
    }

    @Test void delegatedResumeUsesOnlyItsOwnBranchAndNoParentSummary() {
        try (var f = suspended("DELEGATION", "parent")) {
            f.jdbc.update("UPDATE ai_chat_message SET session_id='parent' WHERE id IN (1,2)");
            new AiMessageContextRepository(f.jdbc).initialize(new AiMessageContextRepository.State("s", 0L,
                    null, null, null, null), List.of(new AiMessageContextRepository.Entry("parent", 1L),
                    new AiMessageContextRepository.Entry("parent", 2L), new AiMessageContextRepository.Entry("s", 3L),
                    new AiMessageContextRepository.Entry("s", 4L), new AiMessageContextRepository.Entry("s", 5L)), 1L, "INITIAL");
            var payload = mock(ContinuationPayload.class);
            when(payload.messages()).thenReturn(List.of(key(5)));
            assertThat(resume(f, payload, ChatSessionLinks.NONE, "parent")).extracting(Message::getText)
                    .containsExactly("same", "ordinary", "same");
            verifyNoInteractions(depend(AiSessionAccess.class), attachments, compaction);
        }
    }

    @Test void generationCanOnlyRestoreItsOwnAdmittedTask() {
        try (var f = suspended("FINDING_GENERATION", "88")) {
            var links = ChatSessionLinks.forGeneration(new FindingScriptRef(88, "host", 1, HostSecurityScriptKind.VERIFY, 1));
            var payload = mock(ContinuationPayload.class);
            when(payload.messages()).thenReturn(List.of(key(5)));
            assertThat(resume(f, payload, links, null)).extracting(Message::getText)
                    .containsExactly("{\"task\":\"GENERATE_FINDING_SCRIPT\",\"findingId\":88,\"kind\":\"VERIFY\"}");
            verifyNoInteractions(attachments, compaction);
        }
    }

    @SuppressWarnings("unchecked")
    @Test void checkpointReplacesCoveredMessagesAndKeepsTheLatestUserTurn() {
        List<AiChatMessage> all = List.of(
                message(1, "user", "old request"),
                message(2, "assistant", "old answer"),
                message(3, "user", "kept request"),
                message(4, "assistant", "kept answer"),
                message(5, "user", "current request"));
        List<AiChatMessage> tail = all.subList(2, 5);
        when(compaction.checkpointContext("s", all, 1L)).thenReturn(
                new ChatContextCompactionService.CheckpointContext(
                        "<conversation-checkpoint><summary>old facts</summary></conversation-checkpoint>",
                        tail));

        List<Message> built = ReflectionTestUtils.invokeMethod(service, "buildMessages", all, 1L, "s", AiChatService.HistoryScope.GLOBAL);

        assertThat(built).hasSize(4);
        assertThat(built.get(0).getText()).contains("<conversation-checkpoint>", "old facts");
        assertThat(built.subList(1, built.size())).extracting(Message::getText)
                .containsExactly("kept request", "kept answer", "current request");
    }

    @SuppressWarnings("unchecked")
    @Test void restoredCheckpointIncludesVerifiedOutcomesFromCoveredAndRetainedTurnsOnce() {
        var all = List.of(message(1, "user", "old"), message(2, "assistant", "old reply"),
                message(3, "user", "retained"), message(4, "assistant", "reply"), message(5, "user", "current"));
        when(compaction.checkpointContext("s", all, 1L)).thenReturn(
                new ChatContextCompactionService.CheckpointContext("checkpoint", all.subList(2, 5)));
        when(depend(HistoryReceipts.class).forHistory("s", 1L, all)).thenReturn(Map.of(
                1L, List.of(new UserMessage("task_51")), 3L, List.of(new UserMessage("answer"))));
        List<Message> built = ReflectionTestUtils.invokeMethod(service, "buildMessages", all, 1L, "s", AiChatService.HistoryScope.GLOBAL);
        assertThat(built).extracting(Message::getText)
                .containsExactly("checkpoint", "task_51", "retained", "answer", "reply", "current");
    }

    @Test void noCheckpointUsesTheFullActiveHistory() {
        List<AiChatMessage> all = List.of(
                message(1, "user", "one"),
                message(2, "assistant", "two"),
                message(3, "user", "three"));
        when(compaction.checkpointContext("s", all, 1L)).thenReturn(null);

        List<Message> built = ReflectionTestUtils.invokeMethod(service, "buildMessages", all, 1L, "s", AiChatService.HistoryScope.GLOBAL);

        assertThat(built).extracting(Message::getText).containsExactly("one", "two", "three");
    }

    @Test void revokedContentStaysOutOfThePromptWithoutDeletingValidHistory() {
        var all = List.of(message(1, "user", "old"), message(2, "assistant", "ordinary"),
                message(3, "user", "lookup"), message(4, "assistant", "WITHDRAWN"),
                message(5, "user", "current"));
        when(depend(ModelHistory.class).excluded(all)).thenReturn(Set.of(4L));

        List<Message> built = ReflectionTestUtils.invokeMethod(service, "buildMessages", all, 1L, "s", AiChatService.HistoryScope.GLOBAL);

        assertThat(built).extracting(Message::getText).containsExactly("old", "ordinary", "lookup", "current");
        assertThat(all.get(3).getContent()).isEqualTo("WITHDRAWN");
    }

    private static AiChatMessage message(long id, String role, String content) {
        AiChatMessage message = new AiChatMessage();
        message.setId(id);
        message.setSessionId("s");
        message.setRole(role);
        message.setContent(content);
        return message;
    }
}
