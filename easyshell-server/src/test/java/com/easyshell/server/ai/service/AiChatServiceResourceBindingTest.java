package com.easyshell.server.ai.service;

import com.easyshell.server.ai.model.dto.AiChatRequest;
import com.easyshell.server.ai.evidence.IncidentReviews;
import com.easyshell.server.ai.orchestrator.ContinuationPayload;
import com.easyshell.server.ai.orchestrator.OrchestratorRequest;
import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.orchestrator.OrchestratorEngine;
import com.easyshell.server.ai.orchestrator.AgentEvent;
import com.easyshell.server.ai.orchestrator.OrchestrationRun;
import com.easyshell.server.ai.resource.*;
import com.easyshell.server.ai.resourcechat.BoundResourceChatRunner;
import com.easyshell.server.ai.model.entity.AiChatMessage;
import com.easyshell.server.service.AuditLogService;
import reactor.core.publisher.Flux;
import com.easyshell.server.ai.repository.AiChatMessageRepository;
import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.ai.security.AiSessionAccess;
import com.easyshell.server.ai.security.ChatAdmissionRejection;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.hostsecurity.entity.HostSecurityScan;
import com.easyshell.server.hostsecurity.model.HostSecurityScanStatus;
import com.easyshell.server.hostsecurity.model.HostSecurityScanType;
import com.easyshell.server.hostsecurity.repository.HostSecurityScanRepository;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.security.LiteUserAccess;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.util.ReflectionTestUtils;

import java.lang.reflect.Constructor;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class AiChatServiceResourceBindingTest {
    private static final String CONNECTOR_ID = "0123456789abcdef0123456789abcdef";
    private static final String CONNECTOR = CONNECTOR_ID + ":" + Long.MAX_VALUE;
    private final Map<Class<?>, Object> dependencies = new HashMap<>();
    private final LiteUserAccess users = mock(LiteUserAccess.class);
    private AiChatService service;
    private AiChatSessionRepository sessions;
    private final ResourceAgentService resources = mock(ResourceAgentService.class);
    private final com.easyshell.server.repository.ClusterRepository clusters =
            mock(com.easyshell.server.repository.ClusterRepository.class);

    @BeforeEach void setUp() throws Exception {
        Constructor<?> constructor = AiChatService.class.getDeclaredConstructors()[0];
        Object[] arguments = new Object[constructor.getParameterCount()];
        for (int i = 0; i < arguments.length; i++) {
            arguments[i] = dependencies.computeIfAbsent(constructor.getParameterTypes()[i], type -> mock(type));
        }
        service = (AiChatService) constructor.newInstance(arguments);
        ReflectionTestUtils.setField(service, "chatRuns", new AiChatRuns());
        sessions = dependency(AiChatSessionRepository.class);
        // The service now consumes the active branch projection. These legacy-resource fixtures
        // have no reverts/forks, so their active history is exactly the repository fixture history.
        when(dependency(com.easyshell.server.ai.context.AiMessageContextService.class)
                .activeMessages(anyString(), anyLong())).thenAnswer(call ->
                dependency(AiChatMessageRepository.class).findBySessionIdOrderByCreatedAtAsc(call.getArgument(0)));
        when(dependency(com.easyshell.server.ai.context.AiMessageContextService.class)
                .activeMessageViews(anyString(), anyLong())).thenAnswer(call ->
                dependency(AiChatMessageRepository.class).findBySessionIdOrderByCreatedAtAsc(call.getArgument(0)).stream()
                        .map(message -> {
                            var view = new com.easyshell.server.ai.context.AiMessageContextService.ContextMessage(message.getSessionId());
                            view.setId(message.getId()); view.setSessionId(call.getArgument(0));
                            view.setRole(message.getRole()); view.setContent(message.getContent());
                            view.setProcessData(message.getProcessData());
                            return view;
                        }).toList());
        var messageIds = new java.util.concurrent.atomic.AtomicLong();
        when(dependency(AiChatMessageRepository.class).save(any(AiChatMessage.class))).thenAnswer(call -> {
            AiChatMessage message = call.getArgument(0);
            message.setId(messageIds.incrementAndGet());
            return message;
        });
        when(dependency(AiChatMessageRepository.class).saveAndFlush(any(AiChatMessage.class))).thenAnswer(call -> {
            AiChatMessage message = call.getArgument(0);
            message.setId(messageIds.incrementAndGet());
            return message;
        });
        when(sessions.findByIdForUpdate(anyString())).thenAnswer(call -> sessions.findById(call.getArgument(0)));
        ReflectionTestUtils.setField(service, "legacyWriter", new com.easyshell.server.ai.security.AiLegacySessionWriter(
                sessions, dependency(AiChatMessageRepository.class)));
        when(dependency(com.easyshell.server.ai.context.ChatExecutionModeWriter.class)
                .saveUserMessage(anyString(), any(), anyList(), anyLong(), any(), any())).thenAnswer(call -> {
            var legacy = (com.easyshell.server.ai.security.AiLegacySessionWriter)
                    ReflectionTestUtils.getField(service, "legacyWriter");
            return new com.easyshell.server.ai.context.ChatExecutionModeWriter(legacy,
                    dependency(AiChatMessageRepository.class)).saveUserMessage(call.getArgument(0), call.getArgument(1),
                    call.getArgument(2), call.getArgument(3), call.getArgument(4), call.getArgument(5));
        });
        ReflectionTestUtils.setField(service, "liteUsers", users);
        ReflectionTestUtils.setField(service, "sessionAccess", new AiSessionAccess(sessions, users, resources));
        ReflectionTestUtils.setField(service, "sessionWorkspaces", new AiSessionWorkspaceService(sessions, clusters, users));
        when(dependency(WorkspaceTargetResolver.class).capture(any(), any(), anyLong(), any())).thenAnswer(call -> {
            AiChatSession session = call.getArgument(0);
            if (session.getWorkspaceClusterId() == null) return null;
            var scope = new ResourceScope("workspace-resource", ResourceType.CLUSTER,
                    session.getWorkspaceClusterId().toString(), 0, call.getArgument(2), call.getArgument(3), List.of(), 1L);
            return new WorkspaceTargetResolver.Capture(session.getWorkspaceClusterId(),
                    new com.easyshell.server.ai.tool.scope.AiToolContext(call.getArgument(2), call.getArgument(3),
                            session.getId(), new com.easyshell.server.ai.tool.scope.AiToolContext.Resource(scope)));
        });
    }

    private <T> T dependency(Class<T> type) { return type.cast(dependencies.get(type)); }

    @ParameterizedTest
    @CsvSource({"invalid,400", "duplicate,400", "knowledge,400", "skill,400", "mcp,400", "blank,400",
            "incident,400", "connector,400", "attachment,400", "confirmed,400", "redacted,400",
            "disabled,403", "relay,403", "startup,403"})
    void rejectsDraftReferencesBeforeAnyReservationOrDispatch(String reason, int code) {
        var input = request(null);
        input.setInteractiveChat(true);
        input.setEnableTools(null);
        input.setMessage("@record:ops:1 Explain");
        when(dependency(SensitiveDataFilter.class).filter(anyString())).thenAnswer(call -> call.getArgument(0));
        switch (reason) {
            case "invalid" -> input.setMessage("@block:external:fake Explain");
            case "duplicate" -> input.setMessage("@record:ops:1 @record:ops:2 Compare");
            case "knowledge" -> input.setMessage("@knowledge:kb_test @record:ops:1 Explain");
            case "skill" -> input.setMessage("@record:ops:1 @skill:ext_" + "a".repeat(40) + " Explain");
            case "mcp" -> input.setMessage("@mcp:ext_" + "a".repeat(40) + " @record:ops:1 Explain");
            case "blank" -> input.setMessage("@record:security_scan:1 \n ");
            case "incident" -> input.setIncidentRef("ops:1");
            case "connector" -> input.setConnectorId(CONNECTOR);
            case "attachment" -> input.setAttachmentIds(List.of("attachment"));
            case "confirmed" -> input.setPlanConfirmed(true);
            case "redacted" -> when(dependency(SensitiveDataFilter.class).filter(input.getMessage())).thenReturn("***");
            case "disabled" -> input.setEnableTools(false);
            case "relay" -> input.setInteractiveChat(false);
            case "startup" -> { }
            default -> throw new AssertionError(reason);
        }
        assertRejectedBeforeReservation(input, code, "startup".equals(reason));
    }

    private AiChatRequest connectorRequest() {
        var input = request(null);
        input.setInteractiveChat(true);
        input.setEnableTools(null);
        input.setConnectorId(CONNECTOR);
        return input;
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "manuals:3", CONNECTOR_ID, CONNECTOR_ID + ":", CONNECTOR_ID + ":0",
            CONNECTOR_ID + ":03", CONNECTOR_ID + ":-1", CONNECTOR_ID + ":+1", CONNECTOR_ID + ":3:4",
            CONNECTOR_ID + ":9223372036854775808", "0123456789ABCDEF0123456789ABCDEF:3",
            " " + CONNECTOR, CONNECTOR + " "})
    void rejectsMalformedConnectorBeforeAnyReservationOrDispatch(String selection) {
        var input = connectorRequest();
        input.setConnectorId(selection);
        assertRejectedBeforeReservation(input, 400, false);
    }

    @ParameterizedTest
    @CsvSource({"knowledge,400", "mcp,400", "skill,400", "record,400", "block,400", "blank,400",
            "bad-knowledge,400", "bad-mcp,400", "bad-skill,400", "bad-block,400", "bad-record,400",
            "attachment,400", "confirmed,400", "incident,400", "plan,400", "disabled,400",
            "queued-mix,400", "relay,403", "startup,403"})
    void rejectsIncompatibleConnectorBeforeAnyReservationOrDispatch(String reason, int code) {
        var input = connectorRequest();
        switch (reason) {
            case "knowledge" -> input.setMessage("@knowledge:kb_team Explain");
            case "mcp" -> input.setMessage("@mcp:ext_" + "a".repeat(40) + " Explain");
            case "skill" -> input.setMessage("@skill:ext_" + "b".repeat(40) + "#references/guide.md Explain");
            case "record" -> input.setMessage("@record:ops_plan:1 Explain");
            case "block" -> input.setMessage("@block:local:kbe_guide:2:" + "a".repeat(64) + ":1 Explain");
            case "blank" -> input.setMessage(" \t\n");
            case "bad-knowledge" -> input.setMessage("\t@knowledge:not_a_base Explain");
            case "bad-mcp" -> input.setMessage(" \n@mcp: Explain");
            case "bad-skill" -> input.setMessage("\u2003@skill:ext_short Explain");
            case "bad-block" -> input.setMessage("@block:external:fake Explain");
            case "bad-record" -> input.setMessage("@record:ops:01 Explain");
            case "attachment" -> input.setAttachmentIds(List.of("attachment"));
            case "confirmed" -> input.setPlanConfirmed(true);
            case "incident" -> input.setIncidentRef("ops:1");
            case "plan" -> input.setExecutionMode(com.easyshell.server.ai.context.ChatExecutionMode.PLAN);
            case "disabled" -> input.setEnableTools(false);
            case "queued-mix" -> {
                input.setInteractiveChat(false);
                input.setQueuedChat(true);
                input.setAttachmentIds(List.of("attachment"));
            }
            case "relay" -> input.setInteractiveChat(false);
            case "startup" -> { }
            default -> throw new AssertionError(reason);
        }
        assertRejectedBeforeReservation(input, code, "startup".equals(reason));
    }

    private void assertRejectedBeforeReservation(AiChatRequest input, int code, boolean startup) {
        var reviews = mock(IncidentReviews.class);
        var continuations = mock(AiChatContinuationService.class);
        ReflectionTestUtils.setField(service, "incidentReviews", reviews);
        ReflectionTestUtils.setField(service, "continuations", continuations);
        if (startup) {
            assertThatThrownBy(() -> service.startOperationsRun(input, 2L, "ai-ops", (run, sid) -> fail("registered")))
                    .isInstanceOfSatisfying(ChatAdmissionRejection.class, error -> assertThat(error.getCode()).isEqualTo(code));
        } else {
            assertThatThrownBy(() -> service.startRun(input, 2L, "ip"))
                    .isInstanceOfSatisfying(ChatAdmissionRejection.class, error -> assertThat(error.getCode()).isEqualTo(code));
            assertThatThrownBy(() -> service.chatStream(input, 2L, "ip"))
                    .isInstanceOfSatisfying(ChatAdmissionRejection.class, error -> assertThat(error.getCode()).isEqualTo(code));
        }
        verifyNoInteractions(reviews, continuations, sessions, resources, dependency(WorkspaceTargetResolver.class),
                dependency(com.easyshell.server.ai.context.SessionMutationLease.class),
                dependency(com.easyshell.server.ai.attachment.AttachmentService.class),
                dependency(AiChatMessageRepository.class), dependency(HumanTurnProof.class), dependency(OrchestratorEngine.class));
    }

    @Test
    void connectorCannotReserveAnImplicitIncidentOrCancelItsWait() {
        var reviews = mock(IncidentReviews.class);
        var continuations = mock(AiChatContinuationService.class);
        ReflectionTestUtils.setField(service, "incidentReviews", reviews);
        ReflectionTestUtils.setField(service, "continuations", continuations);
        var input = connectorRequest();
        when(reviews.reference(input)).thenReturn("ops:42");
        assertThatThrownBy(() -> service.startRun(input, 2L, "ip"))
                .isInstanceOfSatisfying(ChatAdmissionRejection.class, error -> assertThat(error.getCode()).isEqualTo(400));
        verify(reviews).reference(input);
        verifyNoMoreInteractions(reviews);
        verifyNoInteractions(continuations, sessions, dependency(com.easyshell.server.ai.context.SessionMutationLease.class),
                dependency(AiChatMessageRepository.class), dependency(OrchestratorEngine.class));
    }

    @Test
    void absentConnectorPreservesLegacyPlainTextAndAttachmentAdmission() {
        readyBound();
        ReflectionTestUtils.setField(service, "legacyWriter", stubWriter());
        when(dependency(OrchestratorEngine.class).process(any(), any())).thenReturn(Flux.empty());
        var input = request(null);
        input.setMessage("@skill:invalid Explain");
        input.setAttachmentIds(List.of("attachment"));
        input.setPlanConfirmed(true);
        service.chatStream(input, 2L, "ip").blockLast();
        verify(dependency(com.easyshell.server.ai.attachment.AttachmentService.class), times(2))
                .resolveForChat(List.of("attachment"), "s", 2L);
        var captured = org.mockito.ArgumentCaptor.forClass(OrchestratorRequest.class);
        verify(dependency(OrchestratorEngine.class)).process(captured.capture(), any());
        assertThat(captured.getValue().getConnectorId()).isNull();
        assertThat(captured.getValue().getUserMessage()).isEqualTo(input.getMessage());
        assertThat(captured.getValue().isPlanConfirmed()).isTrue();
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void authenticatedSiteSelectionsReachGlobalAndResourceRunsWithoutReplacingTheBinding(boolean bound) {
        readyBound();
        if (!bound) stored(null);
        ReflectionTestUtils.setField(service, "incidentReviews", mock(IncidentReviews.class));
        var input = connectorRequest();
        input.setEnableTools(true);
        input.setViewerZone("Asia/Shanghai");
        input.setMessage("Explain the inline @knowledge:kb_team mention");
        input.setAttachmentIds(List.of());
        input.setPlanConfirmed(false);
        when(dependency(OrchestratorEngine.class).process(any(), any())).thenReturn(Flux.empty());
        service.chatStream(input, 2L, "ip").blockLast();
        var captured = org.mockito.ArgumentCaptor.forClass(OrchestratorRequest.class);
        verify(dependency(OrchestratorEngine.class)).process(captured.capture(), any());
        var turn = captured.getValue();
        assertThat(turn.isSiteInteractive()).isTrue();
        assertThat(turn.isInteractiveChat()).isEqualTo(!bound);
        assertThat(turn.getViewerZone()).isEqualTo("Asia/Shanghai");
        assertThat(turn.getConnectorId()).isEqualTo(CONNECTOR);
        assertThat(turn.getUserMessage()).isEqualTo(input.getMessage());
        assertThat(turn.getUserId()).isEqualTo(2L);
        if (bound) assertThat(turn.getToolContext().scope())
                .isEqualTo(new com.easyshell.server.ai.tool.scope.AiToolContext.Resource(frozen()));
        else assertThat(turn.getToolContext()).isNull();
    }

    @Test
    void isolatedReviewRegistersOnlyTheActualRootAndNeverCancelsTheOriginalWait() {
        readyBound();
        var reviews = mock(IncidentReviews.class);
        var turns = mock(ChatTurnService.class);
        var continuations = mock(AiChatContinuationService.class);
        ReflectionTestUtils.setField(service, "incidentReviews", reviews);
        ReflectionTestUtils.setField(service, "chatTurns", turns);
        ReflectionTestUtils.setField(service, "continuations", continuations);
        when(reviews.reserve(any(), eq(2L), any())).thenReturn(new IncidentReviews.Admission(null, "ops:42", true));
        when(sessions.save(any())).thenAnswer(call -> {
            var root = call.getArgument(0, AiChatSession.class);
            when(sessions.findById(root.getId())).thenReturn(Optional.of(root));
            return root;
        });
        when(dependency(OrchestratorEngine.class).process(any(), any())).thenReturn(Flux.empty());
        var input = request("resource-1");
        input.setInteractiveChat(true);
        input.setIncidentRef("ops:42");
        input.setViewerZone("Asia/Shanghai");
        input.setEnableTools(true);
        input.setPlanConfirmed(true);
        input.setTargetAgentIds(List.of("untrusted-host"));
        input.setWorkspaceClusterId(42L);
        var started = service.startRun(input, 2L, "ip");
        service.runEvents(started.runId(), 2L, 0).blockLast();
        assertThat(started.sessionId()).startsWith("chat_").isNotEqualTo("s");
        var created = org.mockito.ArgumentCaptor.forClass(AiChatSession.class);
        verify(sessions, atLeastOnce()).save(created.capture());
        var root = created.getValue();
        assertThat(root.getId()).isEqualTo(started.sessionId());
        assertThat(root.getUserId()).isEqualTo(2L);
        assertThat(root.getReviewIncidentRef()).isEqualTo("ops:42");
        assertThat(root.getResourceAgentId()).isNull();
        assertThat(root.getWorkspaceClusterId()).isNull();
        verify(turns).startFollowUp(started.sessionId(), 2L, started.runId());
        verifyNoInteractions(continuations);
        var captured = org.mockito.ArgumentCaptor.forClass(OrchestratorRequest.class);
        verify(dependency(OrchestratorEngine.class)).process(captured.capture(), any());
        var turn = captured.getValue();
        assertThat(turn.getHistory()).extracting(org.springframework.ai.chat.messages.Message::getText)
                .containsExactly("hello");
        assertThat(turn.getIncidentRef()).isEqualTo("ops:42");
        assertThat(turn.getViewerZone()).isEqualTo("Asia/Shanghai");
        assertThat(turn.isReviewOnly()).isTrue();
        assertThat(turn.isSiteInteractive()).isTrue();
        assertThat(turn.isPlanConfirmed()).isFalse();
        assertThat(turn.getTargetAgentIds()).isNull();
        verifyNoInteractions(dependency(WorkspaceTargetResolver.class), resources);
    }

    @Test
    void queuedDraftUsesTheWaitingInvestigationHandoffWithoutAddingAnImplicitSecondSource() {
        readyBound();
        var reviews = mock(IncidentReviews.class);
        var turns = mock(ChatTurnService.class);
        var continuations = mock(AiChatContinuationService.class);
        ReflectionTestUtils.setField(service, "incidentReviews", reviews);
        ReflectionTestUtils.setField(service, "chatTurns", turns);
        ReflectionTestUtils.setField(service, "continuations", continuations);
        var input = request(null);
        input.setSessionId("ops_incident_waiting");
        input.setMessage("@record:security_scan:9 Explain the finding");
        input.setQueuedChat(true);
        input.setEnableTools(true);
        when(reviews.reserve(eq(input), eq(2L), any())).thenReturn(new IncidentReviews.Admission(null, "ops:42", true));
        when(sessions.save(any())).thenAnswer(call -> {
            var root = call.getArgument(0, AiChatSession.class);
            when(sessions.findById(root.getId())).thenReturn(Optional.of(root));
            return root;
        });
        when(dependency(OrchestratorEngine.class).process(any(), any())).thenReturn(Flux.empty());
        var started = service.startRun(input, 2L, "ip");
        service.runEvents(started.runId(), 2L, 0).blockLast(java.time.Duration.ofSeconds(5));
        assertThat(started.sessionId()).startsWith("chat_").isNotEqualTo(input.getSessionId());
        var root = sessions.findById(started.sessionId()).orElseThrow();
        assertThat(root.getReviewIncidentRef()).isEqualTo("ops:42");
        verify(reviews).revalidate(root, 2L, "ops:42", true);
        verify(turns).startFollowUp(started.sessionId(), 2L, started.runId());
        verifyNoInteractions(continuations, dependency(WorkspaceTargetResolver.class), resources, dependency(HumanTurnProof.class));
        var captured = org.mockito.ArgumentCaptor.forClass(OrchestratorRequest.class);
        verify(dependency(OrchestratorEngine.class)).process(captured.capture(), any());
        var turn = captured.getValue();
        assertThat(turn.isReviewOnly()).isTrue();
        assertThat(turn.isSiteInteractive()).isTrue();
        assertThat(turn.getIncidentRef()).isNull();
        assertThat(turn.getUserMessage()).isEqualTo(input.getMessage());
        assertThat(turn.getHistory()).extracting(org.springframework.ai.chat.messages.Message::getText)
                .containsExactly("Explain the finding");
    }

    @Test
    void evidenceResultsDoNotLeakToRunReplayOrPersistedSegments() {
        readyBound();
        ReflectionTestUtils.setField(service, "incidentReviews", mock(IncidentReviews.class));
        var input = request(null);
        input.setEnableTools(true);
        input.setInteractiveChat(true);
        when(dependency(OrchestratorEngine.class).process(any(), any())).thenAnswer(call -> {
            var run = call.getArgument(1, OrchestrationRun.class);
            run.recordToolCall("call", "readKnowledgeBlock", "PRIVATE_ARGS");
            run.recordToolResult("call", "readKnowledgeBlock", "PRIVATE_BODY");
            run.append("answer");
            return Flux.just(AgentEvent.toolCall("readKnowledgeBlock", "PRIVATE_ARGS", "assistant", "call"),
                    AgentEvent.toolResult("readKnowledgeBlock", "PRIVATE_BODY", "assistant"), AgentEvent.done("s"));
        });
        var replay = service.chatStream(input, 2L, "ip").collectList().block();
        assertThat(replay).hasSize(3);
        assertThat(replay.get(0).getToolArgs()).isEqualTo("{}");
        assertThat(replay.get(1).getToolResult()).contains("EVIDENCE").doesNotContain("PRIVATE");
        var saved = org.mockito.ArgumentCaptor.forClass(AiChatMessage.class);
        verify(dependency(AiChatMessageRepository.class)).save(saved.capture());
        assertThat(saved.getValue().getProcessData()).contains("readKnowledgeBlock", "EVIDENCE").doesNotContain("PRIVATE");
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void legacyContinuationDropsUnverifiableMaterialAndRetainsCompletedCallIds(boolean reasoningReplay) {
        readyBound();
        var user = new AiChatMessage();
        user.setSessionId("s");
        user.setRole("user");
        user.setContent("question");
        when(dependency(AiChatMessageRepository.class).findBySessionIdOrderByCreatedAtAsc("s")).thenReturn(List.of(user));
        var row = mock(AiChatContinuationService.Row.class);
        when(row.sessionId()).thenReturn("s");
        when(row.userId()).thenReturn(2L);
        var old = mock(ContinuationPayload.class);
        var tool = new ContinuationPayload.ToolCallPayload("call", "function", "readKnowledgeBlock", "PRIVATE");
        var result = new ContinuationPayload.ToolResponsePayload("call", "readKnowledgeBlock", "PRIVATE");
        when(old.messages()).thenReturn(List.of(
                new ContinuationPayload.MessagePayload("system", "PRIVATE", List.of(), List.of(), null),
                new ContinuationPayload.MessagePayload("user", "PRIVATE", List.of(), List.of(), null),
                new ContinuationPayload.MessagePayload("user", "question", List.of(), List.of(), null),
                new ContinuationPayload.MessagePayload("assistant", "PRIVATE", List.of(tool), List.of(), null,
                        reasoningReplay ? "PRIVATE" : null),
                new ContinuationPayload.MessagePayload("tool", null, List.of(), List.of(result), null)));
        List<org.springframework.ai.chat.messages.Message> messages =
                ReflectionTestUtils.invokeMethod(service, "resumeMessages", old, row);
        assertThat(messages).hasSize(3);
        assertThat(messages.get(0).getText()).isEqualTo("question");
        var envelope = (org.springframework.ai.chat.messages.AssistantMessage) messages.get(1);
        // Scrubbed envelopes are internal bookkeeping, never a synthesized thinking transcript.
        assertThat(envelope.getReasoning()).isEmpty();
        var call = envelope.getToolCalls().get(0);
        assertThat(call.id()).isEqualTo("call");
        assertThat(call.arguments()).isEqualTo("{}");
        var response = ((org.springframework.ai.chat.messages.ToolResponseMessage) messages.get(2)).getResponses().get(0);
        assertThat(response.id()).isEqualTo("call");
        assertThat(response.responseData()).contains("MATERIAL_UNAVAILABLE").doesNotContain("PRIVATE");
        assertThat(messages.toString()).doesNotContain("PRIVATE");
    }

    private com.easyshell.server.ai.security.AiLegacySessionWriter stubWriter() {
        var writer = mock(com.easyshell.server.ai.security.AiLegacySessionWriter.class);
        when(writer.saveUserMessage(anyString(), any(), anyList(), anyLong(), any())).thenAnswer(call -> {
            var message = new AiChatMessage(); message.setSessionId(call.getArgument(0));
            message.setRole("user"); message.setContent(call.getArgument(1));
            return message;
        });
        return writer;
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void boundPlanModeUsesTrustedContextAndPersistsActualUserSnapshotInBothTransports(boolean sync) {
        readyBound();
        var request = request(null);
        request.setExecutionMode(com.easyshell.server.ai.context.ChatExecutionMode.PLAN);
        request.setAgentKey("operations");
        when(dependency(OrchestratorEngine.class).process(any(), any())).thenAnswer(call -> {
            var accepted = call.getArgument(0, com.easyshell.server.ai.orchestrator.OrchestratorRequest.class);
            assertThat(accepted.getExecutionMode()).isEqualTo(com.easyshell.server.ai.context.ChatExecutionMode.PLAN);
            assertThat(accepted.getToolContext().executionMode()).isEqualTo(accepted.getExecutionMode());
            assertThat(accepted.getAgentKey()).isEqualTo("operations");
            assertThat(accepted.getToolContext().scope()).isInstanceOf(com.easyshell.server.ai.tool.scope.AiToolContext.Resource.class);
            call.getArgument(1, OrchestrationRun.class).append("analysis");
            return Flux.just(AgentEvent.done("s"));
        });
        if (sync) assertThat(service.chat(request, 2L, "ip").getContent()).isEqualTo("analysis");
        else service.chatStream(request, 2L, "ip").blockLast();
        var saved = org.mockito.ArgumentCaptor.forClass(AiChatMessage.class);
        verify(dependency(AiChatMessageRepository.class), times(2)).saveAndFlush(saved.capture());
        assertThat(saved.getAllValues()).allSatisfy(message -> {
            assertThat(message.getRole()).isEqualTo("user");
            assertThat(message.getProcessData()).contains("\"executionMode\":\"PLAN\"");
        });
        forbidGlobalInteractions();
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void rootCreationPersistsWorkspaceInBothTransportsAndPreservesAttachments(boolean streaming) {
        ReflectionTestUtils.setField(service, "legacyWriter",
                stubWriter());
        when(clusters.existsById(41L)).thenReturn(true);
        when(sessions.save(any())).thenAnswer(call -> call.getArgument(0));
        when(sessions.findById(anyString())).thenReturn(Optional.empty());
        when(sessions.save(any())).thenAnswer(call -> {
            AiChatSession session = call.getArgument(0);
            when(sessions.findById(session.getId())).thenReturn(Optional.of(session));
            return session;
        });
        var actor = new User(); actor.setUsername("user");
        when(users.requireActive(2L)).thenReturn(actor);
        when(dependency(SensitiveDataFilter.class).filter("hello")).thenReturn("hello");
        var request = request(null);
        request.setSessionId(null);
        request.setWorkspaceClusterId(41L);
        request.setAttachmentIds(List.of("attachment"));
        request.setAgentKey("expert");
        if (streaming) {
            when(dependency(OrchestratorEngine.class).process(any(), any())).thenReturn(Flux.empty());
            service.chatStream(request, 2L, "ip").blockLast();
        }
        else {
            when(dependency(OrchestratorEngine.class).process(any(), any()))
                    .thenReturn(Flux.empty());
            service.chat(request, 2L, "ip");
        }
        var saved = org.mockito.ArgumentCaptor.forClass(AiChatSession.class);
        verify(sessions).save(saved.capture());
        assertThat(saved.getValue().getWorkspaceClusterId()).isEqualTo(41L);
        assertThat(saved.getValue().getResourceAgentId()).isNull();
        assertThat(AiChatService.toSessionVO(saved.getValue()).getWorkspaceClusterId()).isEqualTo(41L);
        verify(dependency(com.easyshell.server.ai.attachment.AttachmentService.class), times(streaming ? 2 : 1))
                .resolveForChat(List.of("attachment"), null, 2L);
        assertThat(request.getAgentKey()).isEqualTo("expert");
        assertThat(request.getTargetAgentIds()).isNull();
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void missingWorkspaceClusterCannotCreateRootInEitherTransport(boolean streaming) {
        when(dependency(SensitiveDataFilter.class).filter("hello")).thenReturn("hello");
        var request = request(null);
        request.setSessionId(null);
        request.setWorkspaceClusterId(99L);
        assertThatThrownBy(() -> {
            if (streaming) service.chatStream(request, 2L, "ip");
            else service.chat(request, 2L, "ip");
        }).hasMessageContaining("Workspace cluster not found");
        verify(sessions, never()).save(any());
        verifyNoInteractions(dependency(ChatModelFactory.class), dependency(OrchestratorEngine.class));
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void existingGlobalOrClusterSessionCannotBeMovedByEitherTransport(boolean streaming) {
        var session = stored(null);
        var request = request(null);
        request.setWorkspaceClusterId(42L);
        for (Long workspace : new Long[]{null, 41L}) {
            session.setWorkspaceClusterId(workspace);
            assertThatThrownBy(() -> {
                if (streaming) service.chatStream(request, 2L, "ip");
                else service.chat(request, 2L, "ip");
            }).hasMessageContaining("Session workspace cannot be changed");
            assertThat(session.getWorkspaceClusterId()).isEqualTo(workspace);
        }
        verify(sessions, never()).save(any());
        verifyNoInteractions(clusters, dependency(com.easyshell.server.ai.attachment.AttachmentService.class),
                dependency(AiChatMessageRepository.class),
                dependency(ChatModelFactory.class), dependency(OrchestratorEngine.class));
    }

    @Test void omittedWorkspaceKeepsExistingClusterAndStreamingRechecksBeforeUserMessage() {
        var session = stored(null);
        session.setWorkspaceClusterId(41L);
        var actor = new User(); actor.setUsername("user");
        when(users.requireActive(2L)).thenReturn(actor);
        when(dependency(SensitiveDataFilter.class).filter("hello")).thenReturn("hello");
        var stream = service.chatStream(request(null), 2L, "ip");
        assertThat(session.getWorkspaceClusterId()).isEqualTo(41L);
        doThrow(new BusinessException(409, "Session workspace cannot be changed"))
                .when(dependency(WorkspaceTargetResolver.class)).revalidate(any(), any());
        assertThatThrownBy(stream::blockLast).hasMessageContaining("Session workspace cannot be changed");
        verifyNoInteractions(clusters, dependency(AiChatMessageRepository.class), dependency(OrchestratorEngine.class));
    }

    @Test void historyProjectionIncludesWorkspaceWithoutLiveClusterLookup() {
        var session = stored(null);
        session.setWorkspaceClusterId(41L);
        when(sessions.findAll(any(org.springframework.data.domain.Sort.class))).thenReturn(List.of(session));
        assertThat(service.listSessions(2L)).singleElement()
                .satisfies(view -> assertThat(view.getWorkspaceClusterId()).isEqualTo(41L));
        verifyNoInteractions(clusters, resources);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.NullSource
    @org.junit.jupiter.params.provider.ValueSource(longs = {41L})
    void startRunCreatesRootWithRequestedGlobalOrClusterWorkspace(Long workspace) {
        when(clusters.existsById(41L)).thenReturn(true);
        when(sessions.save(any())).thenAnswer(call -> call.getArgument(0));
        var actor = new User(); actor.setUsername("user");
        when(users.requireActive(2L)).thenReturn(actor);
        when(dependency(SensitiveDataFilter.class).filter("hello")).thenReturn("hello");
        ReflectionTestUtils.setField(service, "chatRuns", mock(AiChatRuns.class));
        var request = request(null);
        request.setSessionId(null);
        request.setWorkspaceClusterId(workspace);

        service.startRun(request, 2L, "ip");

        var saved = org.mockito.ArgumentCaptor.forClass(AiChatSession.class);
        verify(sessions).save(saved.capture());
        assertThat(saved.getValue().getWorkspaceClusterId()).isEqualTo(workspace);
        assertThat(saved.getValue().getResourceAgentId()).isNull();
        verifyNoInteractions(dependency(OrchestratorEngine.class));
    }

    @Test void startRunCannotMoveAnExistingSession() {
        stored(null).setWorkspaceClusterId(41L);
        var request = request(null);
        request.setWorkspaceClusterId(42L);
        assertThatThrownBy(() -> service.startRun(request, 2L, "ip"))
                .hasMessageContaining("Session workspace cannot be changed");
        verify(sessions, never()).save(any());
        verifyNoInteractions(dependency(AiChatMessageRepository.class), dependency(OrchestratorEngine.class));
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void workspaceUsesUnifiedEngineWithExactContextSlotAndEmptyWorkspaceDisablesTools(boolean empty) {
        var session = stored(null); session.setWorkspaceClusterId(41L);
        var actor = new User(); actor.setUsername("user");
        when(users.requireActive(2L)).thenReturn(actor);
        when(dependency(SensitiveDataFilter.class).filter("hello")).thenReturn("hello");
        ReflectionTestUtils.setField(service, "legacyWriter",
                stubWriter());
        var scope = new ResourceScope("workspace-resource", ResourceType.CLUSTER, "41", 0, 2L, "ip",
                List.of(new ResourceScope.HostTarget("a", 1), new ResourceScope.HostTarget("b", 2),
                        new ResourceScope.HostTarget("outside", 3)), 7L);
        var context = new com.easyshell.server.ai.tool.scope.AiToolContext(2L, "ip", "s",
                new com.easyshell.server.ai.tool.scope.AiToolContext.Selected(
                        com.easyshell.server.ai.tool.scope.ResourceSelection.select(scope,
                                empty ? List.of() : List.of("a", "b"))));
        doReturn(new WorkspaceTargetResolver.Capture(41L, context))
                .when(dependency(WorkspaceTargetResolver.class)).capture(any(), any(), anyLong(), any());
        when(dependency(OrchestratorEngine.class).process(any(), any())).thenReturn(Flux.empty());
        var request = request(null); request.setEnableTools(true);
        request.setAgentKey("security");
        request.setAttachmentIds(List.of("attachment"));
        request.setTargetAgentIds(empty ? List.of() : List.of("a", "b"));
        when(dependency(com.easyshell.server.service.HostAclService.class)
                .canAccess(eq(2L), anyString())).thenReturn(true);

        service.chat(request, 2L, "ip");

        var engine = org.mockito.ArgumentCaptor.forClass(com.easyshell.server.ai.orchestrator.OrchestratorRequest.class);
        verify(dependency(OrchestratorEngine.class)).process(engine.capture(), any());
        assertThat(engine.getValue().getToolContext()).isSameAs(context);
        assertThat(engine.getValue().isEnableTools()).isEqualTo(!empty);
        assertThat(engine.getValue().getAgentKey()).isEqualTo("security");
        assertThat(engine.getValue().getTargetAgentIds()).isNull();
        if (empty) assertThat(engine.getValue().getHistory()).anySatisfy(message ->
                assertThat(message.getText()).contains("no target hosts"));
        verify(dependency(com.easyshell.server.ai.attachment.AttachmentService.class))
                .resolveForChat(List.of("attachment"), "s", 2L);
        verify(dependency(WorkspaceTargetResolver.class)).revalidate(eq(session), any());
        assertThat(session.getResourceAgentId()).isNull();
        assertThat(session.getWorkspaceClusterId()).isEqualTo(41L);
        verify(dependency(ChatModelFactory.class)).getContextWindowSize(any());
        verifyNoMoreInteractions(dependency(ChatModelFactory.class));
        verifyNoInteractions(dependency(BoundResourceChatRunner.class),
                dependency(com.easyshell.server.ai.tool.ScriptExecuteTool.class),
                dependency(com.easyshell.server.ai.tool.ClusterManageTool.class));
    }


    @Test void marksSecurityInvestigationSessionsForTheSidebarFilter() {
        AiChatSession normal = new AiChatSession(); normal.setId("normal"); normal.setUserId(1L); normal.setTitle("Normal chat");
        AiChatSession investigation = new AiChatSession(); investigation.setId("scan-session"); investigation.setUserId(1L); investigation.setTitle("Security scan");
        when(sessions.findAll(any(org.springframework.data.domain.Sort.class)))
                .thenReturn(List.of(normal, investigation));
        var scans = mock(com.easyshell.server.hostsecurity.repository.HostSecurityScanRepository.class);
        when(scans.findAiSessionIdsIn(anyCollection())).thenReturn(List.of("scan-session"));
        ReflectionTestUtils.setField(service, "securityScans", scans);

        assertThat(service.listSessions(2L))
                .extracting(view -> view.getId() + ":" + view.getSecurityInvestigation())
                .containsExactly("normal:false", "scan-session:true");
        verify(scans).findAiSessionIdsIn(argThat(ids -> ids.contains("normal") && ids.contains("scan-session")));
    }

    @Test void singleChatListKeepsArchivedAndOtherUserHistory() {
        AiChatSession direct = new AiChatSession(); direct.setId("direct"); direct.setUserId(1L);
        AiChatSession bound = new AiChatSession(); bound.setId("bound"); bound.setUserId(1L);
        bound.setResourceAgentId("ra"); bound.setArchivedAt(java.time.LocalDateTime.now());
        when(sessions.findAll(any(org.springframework.data.domain.Sort.class)))
                .thenReturn(List.of(direct, bound));
        assertThat(service.listSessions(2L)).extracting(view -> view.getId()).containsExactly("direct", "bound");
        verify(users).requireActive(2L);
        for (AiChatSession session : List.of(direct, bound)) {
            session.setUserId(1L);
            when(sessions.findById(session.getId())).thenReturn(Optional.of(session));
            assertThat(service.requireSessionOwner(session.getId(), 2L)).isSameAs(session);
        }
    }

    private AiChatSession stored(String binding) {
        AiChatSession session = new AiChatSession();
        session.setId("s");
        session.setUserId(1L);
        session.setResourceAgentId(binding);
        when(sessions.findById("s")).thenReturn(Optional.of(session));
        return session;
    }

    private AiChatRequest request(String binding) {
        AiChatRequest request = new AiChatRequest();
        request.setSessionId("s");
        request.setMessage("hello");
        request.setResourceAgentId(binding);
        request.setEnableTools(false);
        request.setSkipPlanning(true);
        return request;
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"resource-1", "resource-2"})
    void bothChatPathsDenyBoundBeforeAnySideEffects(String requestedBinding) {
        stored("resource-1");
        when(resources.readForUserId(anyString(), anyLong(), any())).thenReturn(resolution(false));
        AiChatRequest request = request(requestedBinding);
        assertThatThrownBy(() -> service.chat(request, 2L, "ip")).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> service.chatStream(request, 2L, "ip")).isInstanceOf(BusinessException.class);
        verifyNoInteractions(dependency(AiChatMessageRepository.class),
                dependency(ChatModelFactory.class), dependency(OrchestratorEngine.class));
        verify(sessions, never()).save(any());
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"resource-1"})
    void childSessionsRejectBothChatTransportsBeforePersistenceOrModel(String binding) {
        stored(binding).setParentSessionId("parent");
        assertThatThrownBy(() -> service.chat(request(null), 2L, "ip"))
                .isInstanceOfSatisfying(BusinessException.class, error -> assertThat(error.getCode()).isEqualTo(409));
        assertThatThrownBy(() -> service.chatStream(request(null), 2L, "ip"))
                .isInstanceOfSatisfying(BusinessException.class, error -> assertThat(error.getCode()).isEqualTo(409));
        verifyNoInteractions(resources, dependency(AiChatMessageRepository.class),
                dependency(ChatModelFactory.class), dependency(OrchestratorEngine.class), dependency(BoundResourceChatRunner.class));
        verify(sessions, never()).save(any());
    }

    @Test void childHistoryIsReadableWhileUserProcessDataAndDeletionAreDenied() {
        stored(null).setParentSessionId("parent");
        var message = new AiChatMessage(); message.setRole("assistant"); message.setContent("delegated result");
        when(dependency(AiChatMessageRepository.class).findBySessionIdOrderByCreatedAtAsc("s"))
                .thenReturn(List.of(message));
        assertThat(service.getSessionMessages("s", 2L)).singleElement()
                .satisfies(view -> assertThat(view.getContent()).isEqualTo("delegated result"));
        assertThatThrownBy(() -> service.saveProcessData("s", 2L, "data")).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> service.deleteSession("s", 2L)).isInstanceOf(BusinessException.class);
        verify(dependency(AiChatMessageRepository.class), never()).save(any());
        verify(sessions, never()).delete(any());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void investigationStopRequiresTheScanActorForBothRoutes(boolean bySession) {
        stored(null).setUserId(2L); // Even the transcript owner is not the scan actor.
        var scans = mock(HostSecurityScanRepository.class);
        ReflectionTestUtils.setField(service, "sessionAccess", new AiSessionAccess(sessions, users, resources, scans));
        var runs = new AiChatRuns();
        ReflectionTestUtils.setField(service, "chatRuns", runs);
        var execution = new OrchestrationRun();
        var finalized = new java.util.concurrent.CompletableFuture<Void>();
        var run = runs.start("s", Flux.never(), finalized, () -> execution);
        var scan = new HostSecurityScan();
        scan.setId(11L);
        scan.setActorUserId(1L);
        scan.setAiSessionId("s");
        scan.setActiveSessionId("s");
        scan.setAiRunId(run.runId());
        scan.setStatus(HostSecurityScanStatus.RUNNING);
        when(scans.findByActiveSessionId("s")).thenReturn(Optional.of(scan));
        when(scans.findAllByAiRunId(run.runId())).thenReturn(List.of(scan));
        java.util.function.Consumer<Long> stop = actor -> {
            if (bySession) service.stopSessionRun("s", actor);
            else service.stopRun(run.runId(), actor);
        };
        try {
            for (var type : HostSecurityScanType.values()) {
                scan.setScanType(type);
                assertThatThrownBy(() -> stop.accept(2L)).isInstanceOfSatisfying(BusinessException.class,
                        failure -> assertThat(failure.getCode()).isEqualTo(403));
            }
            assertThat(execution.isCancelled()).isFalse();
            assertThat(runs.activeRunId("s")).isEqualTo(run.runId());
            assertThat(service.runSnapshot(run.runId(), 2L).status()).isEqualTo("RUNNING");
            stop.accept(1L);
            assertThat(execution.isCancelled()).isTrue();
        } finally {
            runs.stop(run.runId());
            finalized.complete(null);
        }
    }

    @Test
    void stopRefusesCrossSessionPointersAndReverseOnlyInvestigationBindings() {
        stored(null);
        var scans = mock(HostSecurityScanRepository.class);
        ReflectionTestUtils.setField(service, "sessionAccess", new AiSessionAccess(sessions, users, resources, scans));
        var runs = mock(AiChatRuns.class);
        ReflectionTestUtils.setField(service, "chatRuns", runs);
        when(runs.activeRunId("s")).thenReturn("mixup");
        when(runs.sessionId("mixup")).thenReturn("other");
        assertThatThrownBy(() -> service.stopSessionRun("s", 1L)).isInstanceOf(BusinessException.class)
                .hasMessage("SESSION_BINDING_CONFLICT");
        var other = new HostSecurityScan();
        other.setId(8L);
        other.setActorUserId(2L);
        other.setAiSessionId("other");
        other.setActiveSessionId("other");
        other.setAiRunId("mixup");
        when(scans.findAllByAiRunId("mixup")).thenReturn(List.of(other));
        when(runs.sessionId("mixup")).thenReturn("s");
        assertThatThrownBy(() -> service.stopRun("mixup", 1L)).isInstanceOf(BusinessException.class)
                .hasMessage("SCAN_ACTOR_MISMATCH");
        assertThatThrownBy(() -> service.stopSessionRun("s", 2L)).isInstanceOf(BusinessException.class)
                .hasMessage("SCAN_RUN_BINDING_CONFLICT");
        verify(runs, never()).stop(anyString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"ordinary", "history", "reference", "plan", "queue", "relay", "resume text"})
    void investigationQuestionsAreRejectedBeforeLeaseRunTurnOrWaitMutation(String kind) {
        stored(null);
        var scans = mock(HostSecurityScanRepository.class);
        when(scans.investigationSession("s")).thenReturn(1);
        ReflectionTestUtils.setField(service, "sessionAccess", new AiSessionAccess(sessions, users, resources, scans));
        var continuations = mock(AiChatContinuationService.class);
        var turns = mock(ChatTurnService.class);
        ReflectionTestUtils.setField(service, "continuations", continuations);
        ReflectionTestUtils.setField(service, "chatTurns", turns);
        var input = request(null);
        input.setInteractiveChat(!"relay".equals(kind) && !"queue".equals(kind));
        input.setQueuedChat("queue".equals(kind));
        input.setEnableTools(true);
        switch (kind) {
            case "reference" -> input.setMessage("@record:security_scan:1 Explain the result");
            case "history" -> input.setMessage("What happened during my last investigation?");
            case "plan" -> input.setExecutionMode(com.easyshell.server.ai.context.ChatExecutionMode.PLAN);
            case "resume text" -> input.setMessage("Resume this investigation");
        }
        for (long actor : List.of(1L, 2L)) {
            assertThatThrownBy(() -> service.startRun(input, actor, "ip", (run, sid) -> fail("registered")))
                    .isInstanceOfSatisfying(ChatAdmissionRejection.class, error -> assertThat(error.getCode()).isEqualTo(409));
            assertThatThrownBy(() -> service.chatStream(input, actor, "ip"))
                    .isInstanceOf(ChatAdmissionRejection.class).hasMessage("INVESTIGATION_SESSION_PROTECTED");
            assertThatThrownBy(() -> service.chat(input, actor, "ip"))
                    .isInstanceOf(ChatAdmissionRejection.class).hasMessage("INVESTIGATION_SESSION_PROTECTED");
        }
        var runs = (AiChatRuns) ReflectionTestUtils.getField(service, "chatRuns");
        assertThat(runs.latest("s")).isNull();
        verifyNoInteractions(continuations, turns, dependency(com.easyshell.server.ai.context.SessionMutationLease.class),
                dependency(AiChatMessageRepository.class), dependency(OrchestratorEngine.class));
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void scheduledAdmissionMustBindTheExactRunAndNeverCancelsAnExistingWait(boolean bind) {
        stored(null);
        var user = new User();
        user.setUsername("scheduler-owner");
        when(users.requireActive(1L)).thenReturn(user);
        when(dependency(SensitiveDataFilter.class).filter("hello")).thenReturn("hello");
        var scheduled = new HostSecurityScan();
        scheduled.setId(3L);
        scheduled.setScanType(HostSecurityScanType.SCHEDULED);
        scheduled.setAiSessionId("s");
        scheduled.setActiveSessionId("s");
        scheduled.setActorUserId(1L);
        var scans = mock(HostSecurityScanRepository.class);
        when(scans.findByActiveSessionId("s")).thenReturn(Optional.of(scheduled));
        when(scans.investigationSession("s")).thenReturn(1);
        ReflectionTestUtils.setField(service, "sessionAccess", new AiSessionAccess(sessions, users, resources, scans));
        var continuations = mock(AiChatContinuationService.class);
        var turns = mock(ChatTurnService.class);
        ReflectionTestUtils.setField(service, "continuations", continuations);
        ReflectionTestUtils.setField(service, "chatTurns", turns);
        when(dependency(OrchestratorEngine.class).process(any(), any())).thenReturn(Flux.empty());
        if (bind) {
            var run = service.startRun(request(null), 1L, "scheduler", (id, sid) -> {
                scheduled.setStatus(HostSecurityScanStatus.RUNNING);
                scheduled.setAiRunId(id);
            });
            service.runEvents(run.runId(), 1L, 0).blockLast(java.time.Duration.ofSeconds(5));
            verify(turns).startFollowUp("s", 1L, run.runId());
            verify(dependency(OrchestratorEngine.class)).process(any(), any());
        } else {
            assertThatThrownBy(() -> service.startRun(request(null), 1L, "scheduler", (id, sid) -> {}))
                    .isInstanceOf(BusinessException.class).hasMessage("SCAN_RUN_BINDING_CONFLICT");
            verifyNoInteractions(turns, dependency(OrchestratorEngine.class));
        }
        verify(continuations, never()).cancelActiveBySession(anyString());
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void explicitStopCancelsChildRunWhileMessageAndPlanAdmissionStayClosed(boolean bound) {
        var child = stored(bound ? "retired-resource" : null);
        child.setParentSessionId("parent"); child.setArchivedAt(java.time.LocalDateTime.now());
        var runs = new AiChatRuns();
        ReflectionTestUtils.setField(service, "chatRuns", runs);
        var execution = new OrchestrationRun();
        var finalized = new java.util.concurrent.CompletableFuture<Void>();
        var run = runs.start("s", Flux.never(), finalized, () -> execution);
        try {
            doThrow(new BusinessException(401, "Inactive account")).when(users).requireActive(2L);
            assertThatThrownBy(() -> service.stopRun(run.runId(), 2L)).isInstanceOf(BusinessException.class);
            assertThat(execution.isCancelled()).isFalse();
            assertThat(runs.snapshot(run.runId()).status()).isEqualTo("RUNNING");

            doReturn(new User()).when(users).requireActive(2L);
            when(sessions.findById("s")).thenReturn(Optional.empty());
            assertThatThrownBy(() -> service.stopRun(run.runId(), 2L))
                    .isInstanceOfSatisfying(BusinessException.class, error -> assertThat(error.getCode()).isEqualTo(404));
            assertThat(execution.isCancelled()).isFalse();
            when(sessions.findById("s")).thenReturn(Optional.of(child));
            assertThatThrownBy(() -> service.requireSessionRunnable("s", 2L)).isInstanceOf(BusinessException.class);
            assertThatThrownBy(() -> service.chat(request(null), 2L, "ip")).isInstanceOf(BusinessException.class);
            service.stopRun(run.runId(), 2L);
            assertThat(execution.isCancelled()).isTrue();
            finalized.complete(null);
            assertThat(runs.snapshot(run.runId()).status()).isEqualTo("CANCELLED");
            service.stopRun(run.runId(), 2L);
            verifyNoInteractions(resources, dependency(AiChatMessageRepository.class),
                    dependency(ChatModelFactory.class), dependency(OrchestratorEngine.class));
        } finally {
            runs.stop(run.runId()); finalized.complete(null);
        }
    }

    @Test void ordinarySessionCannotAcquireBindingThroughChat() {
        stored(null);
        assertThatThrownBy(() -> service.chat(request("resource-1"), 2L, "ip")).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> service.chatStream(request("resource-1"), 2L, "ip")).isInstanceOf(BusinessException.class);
        verifyNoInteractions(dependency(AiChatMessageRepository.class));
        verify(sessions, never()).save(any());
    }

    @Test void subscriptionRechecksDatabaseBeforeMessagesOrEngine() {
        AiChatSession session = stored(null);
        User actor = new User();
        actor.setUsername("other-user");
        when(users.requireActive(2L)).thenReturn(actor);
        when(dependency(SensitiveDataFilter.class).filter("hello")).thenReturn("hello");
        var stream = service.chatStream(request(null), 2L, "ip");
        session.setResourceAgentId("resource-1");
        assertThatThrownBy(stream::blockLast).isInstanceOf(BusinessException.class);
        verify(sessions, atLeast(2)).findById("s");
        verifyNoInteractions(dependency(AiChatMessageRepository.class), dependency(OrchestratorEngine.class));
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void waitingContinuationIsCancelledOnlyAfterNewRunBinds(boolean bound) {
        if (bound) readyBound();
        else {
            stored(null);
            User actor = new User(); actor.setUsername("other-user");
            when(users.requireActive(2L)).thenReturn(actor);
            when(dependency(SensitiveDataFilter.class).filter("hello")).thenReturn("hello");
        }
        var continuations = mock(AiChatContinuationService.class);
        ReflectionTestUtils.setField(service, "continuations", continuations);
        var engine = dependency(OrchestratorEngine.class);
        var failure = new IllegalStateException("Binding failed");
        assertThatThrownBy(() -> service.startRun(request(null), 2L, "ip", (runId, sessionId) -> {
            verifyNoInteractions(continuations, engine);
            throw failure;
        })).isSameAs(failure);
        verifyNoInteractions(continuations, engine);

        when(engine.process(any(), any())).thenReturn(Flux.empty());
        var run = service.startRun(request(null), 2L, "ip", (runId, sessionId) -> {
            assertThat(sessionId).isEqualTo("s");
            verifyNoInteractions(continuations);
        });
        service.runEvents(run.runId(), 2L, 0).blockLast(java.time.Duration.ofSeconds(5));
        var order = inOrder(continuations, engine);
        order.verify(continuations).cancelActiveBySession("s");
        order.verify(engine).process(any(), any());
    }

    @Test void submittedRunChecksDeletedSessionEvenWhenProjectionWasEvicted() {
        assertThatThrownBy(() -> service.submittedRunSnapshot("evicted", "deleted", 2L))
                .isInstanceOfSatisfying(BusinessException.class, error -> assertThat(error.getCode()).isEqualTo(404));
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void subscriptionRechecksParentBeforePersistingAnyUserMessage(boolean bound) {
        if (bound) readyBound();
        else {
            stored(null);
            User actor = new User(); actor.setUsername("other-user");
            when(users.requireActive(2L)).thenReturn(actor);
            when(dependency(SensitiveDataFilter.class).filter("hello")).thenReturn("hello");
        }
        var stream = service.chatStream(request(null), 2L, "ip");
        stored(bound ? "resource-1" : null).setParentSessionId("parent");
        assertThatThrownBy(stream::blockLast)
                .isInstanceOfSatisfying(BusinessException.class, error -> assertThat(error.getCode()).isEqualTo(409));
        verifyNoInteractions(dependency(AiChatMessageRepository.class), dependency(OrchestratorEngine.class),
                dependency(BoundResourceChatRunner.class));
        verify(sessions, never()).save(any());
    }

    @Test void subscriptionRechecksActiveAccount() {
        stored(null);
        User actor = new User();
        actor.setUsername("other-user");
        when(users.requireActive(2L)).thenReturn(actor);
        when(dependency(SensitiveDataFilter.class).filter("hello")).thenReturn("hello");
        var stream = service.chatStream(request(null), 2L, "ip");
        doThrow(new BusinessException(401, "Inactive account")).when(users).requireActive(2L);
        assertThatThrownBy(stream::blockLast).isInstanceOf(BusinessException.class);
        verifyNoInteractions(dependency(AiChatMessageRepository.class), dependency(OrchestratorEngine.class));
    }

    @Test void listReturnsStoredBindingWithoutLiveResourceChecks() {
        AiChatSession bound = new AiChatSession();
        bound.setId("s");
        bound.setUserId(1L);
        bound.setResourceAgentId("retired-resource");
        when(sessions.findAll(any(org.springframework.data.domain.Sort.class))).thenReturn(List.of(bound));
        assertThat(service.listSessions(2L)).singleElement()
                .satisfies(session -> assertThat(session.getResourceAgentId()).isEqualTo("retired-resource"));
    }

    @Test void boundHistoryRemainsReadableAcrossUsersButWritesAreClosed() {
        stored("retired-resource");
        when(dependency(AiChatMessageRepository.class).findBySessionIdOrderByCreatedAtAsc("s")).thenReturn(List.of());
        assertThat(service.getSessionMessages("s", 2L)).isEmpty();
        assertThat(service.requireSessionOwner("s", 2L).getUserId()).isEqualTo(1L);
        assertThatThrownBy(() -> service.saveProcessData("s", 2L, "data")).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> service.deleteSession("s", 2L)).isInstanceOf(BusinessException.class);
        verify(dependency(AiChatMessageRepository.class), never()).save(any());
        verify(sessions, never()).delete(any());
    }

    private ResourceScope frozen() {
        return new ResourceScope("resource-1", ResourceType.CLUSTER, "7", 0, 2L, "ip", List.of(), 1L);
    }

    private ResourceAgentResolution resolution(boolean ready) {
        return new ResourceAgentResolution("resource-1", ResourceType.CLUSTER, "7", 0, "cluster", "resource-cluster",
                new ResourceQualification(true, ResourceQualification.ResourceState.ACTIVE, ready, false,
                        ResourceQualification.Reason.P1_SCOPE_NOT_ENABLED), Optional.of(frozen()));
    }

    private void readyBound() {
        stored("resource-1");
        User actor = new User(); actor.setUsername("other-user");
        when(users.requireActive(2L)).thenReturn(actor);
        when(resources.readForUserId("resource-1", 2L, "ip")).thenReturn(resolution(true));
        when(resources.revalidateReadScope(frozen())).thenReturn(frozen());
        when(dependency(SensitiveDataFilter.class).filter(anyString())).thenAnswer(call -> call.getArgument(0));
    }

    private void forbidGlobalInteractions() {
        verifyNoInteractions(dependency(BoundResourceChatRunner.class), dependency(ChatModelFactory.class),
                dependency(com.easyshell.server.ai.agent.AgentDefinitionRepository.class),
                dependency(com.easyshell.server.ai.tool.ScriptExecuteTool.class),
                dependency(com.easyshell.server.ai.tool.SubAgentTool.class),
                dependency(com.easyshell.server.ai.agent.DelegateTaskTool.class),
                dependency(com.easyshell.server.ai.memory.SessionSummarizer.class));
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void boundSyncAndStreamUseEngineAndOneFinalizerWithOnlyTextHistory(boolean sync) {
        readyBound();
        AiChatMessage system = new AiChatMessage(); system.setRole("system"); system.setContent("global system");
        AiChatMessage tool = new AiChatMessage(); tool.setRole("tool"); tool.setContent("tool data");
        AiChatMessage user = new AiChatMessage(); user.setRole("user"); user.setContent("hello");
        AiChatMessage assistant = new AiChatMessage(); assistant.setRole("assistant"); assistant.setContent("old answer");
        when(dependency(AiChatMessageRepository.class).findBySessionIdOrderByCreatedAtAsc("s"))
                .thenReturn(List.of(system, tool, user, assistant));
        when(dependency(OrchestratorEngine.class).process(any(), any())).thenAnswer(call -> {
            var request = call.getArgument(0, com.easyshell.server.ai.orchestrator.OrchestratorRequest.class);
            assertThat(request.getHistory()).hasSize(2).allSatisfy(message ->
                    assertThat(message).isInstanceOfAny(org.springframework.ai.chat.messages.UserMessage.class,
                            org.springframework.ai.chat.messages.AssistantMessage.class));
            assertThat(request.getToolContext().userId()).isEqualTo(2L);
            assertThat(request.isEnableTools()).isFalse();
            var run = call.getArgument(1, OrchestrationRun.class);
            return Flux.defer(() -> { run.append("answer"); return Flux.just(AgentEvent.content("answer"), AgentEvent.done("s")); });
        });
        if (sync) assertThat(service.chat(request(null), 2L, "ip").getContent()).isEqualTo("answer");
        else assertThat(service.chatStream(request(null), 2L, "ip").collectList().block()).hasSize(2);
        verify(dependency(AiChatMessageRepository.class), times(2)).saveAndFlush(argThat(message -> "user".equals(message.getRole())));
        verify(dependency(AiChatMessageRepository.class), times(1)).save(argThat(message -> "assistant".equals(message.getRole())));
        verify(dependency(AuditLogService.class), times(1)).logSync(eq(2L), eq("other-user"), eq("AI_CHAT"),
                any(), eq("s"), any(), eq("ip"), eq("success"));
        verify(resources, times(sync ? 3 : 5)).readForUserId("resource-1", 2L, "ip");
        forbidGlobalInteractions();
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void errorEventFailsRunAndSyncDoesNotReturnSuccess(boolean sync) {
        readyBound();
        when(dependency(OrchestratorEngine.class).process(any(), any())).thenReturn(Flux.just(AgentEvent.error("failure")));
        if (sync) assertThatThrownBy(() -> service.chat(request(null), 2L, "ip")).isInstanceOf(BusinessException.class);
        else assertThat(service.chatStream(request(null), 2L, "ip").blockLast().getType()).isEqualTo(AgentEvent.Type.ERROR);
        verify(dependency(AuditLogService.class)).logSync(any(), any(), any(), any(), any(), any(), any(), eq("failed"));
        verify(dependency(AiChatMessageRepository.class), never()).save(argThat(message -> "assistant".equals(message.getRole())));
        forbidGlobalInteractions();
    }

    @Test void targetsAreRejectedBeforePersistenceEvenWhenTheyNameScopedHosts() {
        readyBound();
        var request = request(null); request.setTargetAgentIds(List.of("h"));
        assertThatThrownBy(() -> service.chat(request, 2L, "ip")).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> service.chatStream(request, 2L, "ip")).isInstanceOf(BusinessException.class);
        verifyNoInteractions(dependency(AiChatMessageRepository.class),
                dependency(BoundResourceChatRunner.class), resources);
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void staleScopeAtSubscriptionOrInsideLeaseCannotWriteMessages(boolean insideLease) {
        readyBound();
        if (insideLease) when(resources.revalidateReadScope(frozen())).thenReturn(frozen())
                .thenThrow(new BusinessException(409, "Stale"));
        else when(resources.revalidateReadScope(frozen())).thenThrow(new BusinessException(409, "Stale"));
        var stream = service.chatStream(request(null), 2L, "ip");
        assertThatThrownBy(stream::blockLast).isInstanceOf(BusinessException.class);
        verifyNoInteractions(dependency(AiChatMessageRepository.class), dependency(BoundResourceChatRunner.class));
        forbidGlobalInteractions();
        assertThat((Map<?, ?>) ReflectionTestUtils.getField(service, "activeSessionActors")).isEmpty();
    }

    @Test void subscriptionChecksLatestDomainQualificationWithoutClaimingPropertyHotReload() {
        readyBound();
        var stream = service.chatStream(request(null), 2L, "ip");
        when(resources.readForUserId("resource-1", 2L, "ip")).thenReturn(resolution(false));
        assertThatThrownBy(() -> stream.blockLast(java.time.Duration.ofSeconds(3))).isInstanceOf(BusinessException.class);
        verifyNoInteractions(dependency(AiChatMessageRepository.class), dependency(BoundResourceChatRunner.class));
        var runs = (AiChatRuns) ReflectionTestUtils.getField(service, "chatRuns");
        // Admission became invalid before a run was registered; no synthetic failed run is created.
        assertThat(runs.latest("s")).isNull();
        assertThat((Map<?, ?>) ReflectionTestUtils.getField(service, "activeSessionActors")).isEmpty();
        assertThat((Map<?, ?>) ReflectionTestUtils.getField(service, "recoveryRunIds")).isEmpty();
    }

    @Test void leaseChecksQualificationAgainBeforeSavingUserMessage() {
        readyBound();
        when(resources.readForUserId("resource-1", 2L, "ip"))
                .thenReturn(resolution(true), resolution(true), resolution(true), resolution(true), resolution(false));
        var stream = service.chatStream(request(null), 2L, "ip");
        assertThatThrownBy(stream::blockLast).isInstanceOf(BusinessException.class);
        verifyNoInteractions(dependency(AiChatMessageRepository.class), dependency(BoundResourceChatRunner.class));
        verify(dependency(AuditLogService.class)).logSync(any(), any(), any(), any(), any(), any(), any(), eq("failed"));
        assertThat((Map<?, ?>) ReflectionTestUtils.getField(service, "activeSessionActors")).isEmpty();
    }

    @Test void repeatedSubscriptionsReplaySameRunWithoutCallingModelAgain() {
        readyBound();
        var runs = new java.util.HashSet<OrchestrationRun>();
        when(dependency(OrchestratorEngine.class).process(any(), any())).thenAnswer(call -> {
            var run = call.getArgument(1, OrchestrationRun.class); assertThat(runs.add(run)).isTrue();
            return Flux.defer(() -> { run.append("answer"); return Flux.just(AgentEvent.done("s")); });
        });
        var stream = service.chatStream(request(null), 2L, "ip");
        stream.blockLast(); stream.blockLast();
        assertThat(runs).hasSize(1);
        verify(dependency(AuditLogService.class), times(1)).logSync(any(), any(), any(), any(), any(), any(), any(), eq("success"));
        forbidGlobalInteractions();
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void globalChatUsesSameOrchestratorInBothTransports(boolean sync) {
        stored(null);
        User actor = new User(); actor.setUsername("global-user");
        when(users.requireActive(2L)).thenReturn(actor);
        when(dependency(SensitiveDataFilter.class).filter("hello")).thenReturn("hello");
        when(dependency(OrchestratorEngine.class).process(any(), any())).thenAnswer(call -> {
                call.getArgument(1, OrchestrationRun.class).append("global answer");
                return Flux.just(AgentEvent.done("s"));
            });
        if (sync) assertThat(service.chat(request(null), 2L, "ip").getContent()).isEqualTo("global answer");
        else service.chatStream(request(null), 2L, "ip").blockLast();
        verify(dependency(OrchestratorEngine.class)).process(any(), any());
        verifyNoInteractions(resources, dependency(BoundResourceChatRunner.class));
    }

    @Test void assemblingBoundStreamWithoutSubscriptionDoesNotPersistOrExecute() {
        readyBound();
        service.chatStream(request(null), 2L, "ip");
        verifyNoInteractions(dependency(AiChatMessageRepository.class),
                dependency(BoundResourceChatRunner.class), dependency(AuditLogService.class));
    }

    @Test void existingSessionLeaseRejectsBothBoundTransportsBeforePersistence() {
        readyBound();
        @SuppressWarnings("unchecked")
        var leases = (Map<String, Object>) ReflectionTestUtils.getField(service, "activeSessionActors");
        Object existing = new Object();
        leases.put("s", existing);
        try {
            assertThatThrownBy(() -> service.chatStream(request(null), 2L, "ip").blockLast())
                    .isInstanceOf(BusinessException.class);
            assertThatThrownBy(() -> service.chat(request(null), 2L, "ip")).isInstanceOf(BusinessException.class);
            verifyNoInteractions(dependency(AiChatMessageRepository.class),
                    dependency(BoundResourceChatRunner.class), dependency(AuditLogService.class));
            assertThat(leases.get("s")).isSameAs(existing);
        } finally { leases.remove("s", existing); }
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void persistenceDenialDoesNotRunAndLeaseCanBeReused(boolean sync) {
        readyBound();
        var writer = mock(com.easyshell.server.ai.security.AiLegacySessionWriter.class);
        ReflectionTestUtils.setField(service, "legacyWriter", writer);
        doThrow(new BusinessException(409, "Message persistence unavailable"))
                .when(writer).saveUserMessage(anyString(), any(), anyList(), anyLong(), anyList());
        if (sync) assertThatThrownBy(() -> service.chat(request(null), 2L, "ip"))
                .isInstanceOfSatisfying(BusinessException.class, error -> assertThat(error.getCode()).isEqualTo(409));
        else assertThatThrownBy(() -> service.chatStream(request(null), 2L, "ip").blockLast())
                .isInstanceOfSatisfying(BusinessException.class, error -> assertThat(error.getCode()).isEqualTo(409));
        verifyNoInteractions(dependency(AiChatMessageRepository.class), dependency(BoundResourceChatRunner.class));
        verify(dependency(AuditLogService.class), times(1)).logSync(eq(2L), eq("other-user"), eq("AI_CHAT"),
                any(), eq("s"), any(), eq("ip"), eq("failed"));
        assertThat((Map<?, ?>) ReflectionTestUtils.getField(service, "activeSessionActors")).isEmpty();

        ReflectionTestUtils.setField(service, "legacyWriter", new com.easyshell.server.ai.security.AiLegacySessionWriter(
                sessions, dependency(AiChatMessageRepository.class)));
        when(dependency(OrchestratorEngine.class).process(any(), any())).thenAnswer(call -> {
            call.getArgument(1, OrchestrationRun.class).append("accepted");
            return Flux.just(AgentEvent.done("s"));
        });
        assertThat(service.chat(request(null), 2L, "ip").getContent()).isEqualTo("accepted");
        verify(dependency(AiChatMessageRepository.class), times(2)).saveAndFlush(argThat(message -> "user".equals(message.getRole())));
        verify(dependency(AiChatMessageRepository.class), times(1)).save(argThat(message -> "assistant".equals(message.getRole())));
        verify(dependency(AuditLogService.class), times(1)).logSync(any(), any(), any(), any(), any(), any(), any(), eq("success"));
        verify(dependency(AuditLogService.class), times(2)).logSync(any(), any(), any(), any(), any(), any(), any(), any());
        forbidGlobalInteractions();
    }

    @Test void boundCancellationKeepsSharedLeaseUntilWorkerExitAndFinalizer() throws Exception {
        readyBound();
        var entered = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        var worker = java.util.concurrent.Executors.newSingleThreadExecutor();
        when(dependency(OrchestratorEngine.class).process(any(), any())).thenAnswer(call -> {
            var run = call.getArgument(1, OrchestrationRun.class);
            return Flux.<AgentEvent>create(sink -> run.start(worker, () -> {
                run.append("partial");
                entered.countDown();
                try {
                    if (!release.await(5, java.util.concurrent.TimeUnit.SECONDS)) throw new AssertionError("worker timeout");
                } catch (InterruptedException failure) { throw new AssertionError(failure); }
            }));
        });
        var subscription = service.chatStream(request(null), 2L, "ip").subscribe();
        try {
            assertThat(entered.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            subscription.dispose();
            var runs = (AiChatRuns) ReflectionTestUtils.getField(service, "chatRuns");
            assertThat(runs.latest("s").status()).isEqualTo("RUNNING");
            service.stopRun(runs.latest("s").runId(), 2L);
            assertThat(((Map<?, ?>) ReflectionTestUtils.getField(service, "activeSessionActors")).containsKey("s")).isTrue();
            assertThatThrownBy(() -> service.chat(request(null), 2L, "ip")).isInstanceOf(BusinessException.class);
            verify(dependency(AiChatMessageRepository.class), never()).save(argThat(message -> "assistant".equals(message.getRole())));
            release.countDown();
            worker.submit(() -> {}).get(5, java.util.concurrent.TimeUnit.SECONDS);
            assertThat((Map<?, ?>) ReflectionTestUtils.getField(service, "activeSessionActors")).isEmpty();
            verify(dependency(AiChatMessageRepository.class), times(1)).save(argThat(message ->
                    "assistant".equals(message.getRole()) && "partial".equals(message.getContent())));
            verify(dependency(AuditLogService.class), times(1)).logSync(any(), any(), any(), any(), any(), any(), any(), eq("cancelled"));
            forbidGlobalInteractions();
        } finally {
            subscription.dispose(); release.countDown(); worker.shutdownNow();
        }
    }

    @Test void boundSyncWaitsForWorkerAndFinalizerAndDoesNotAcceptAuditFailure() throws Exception {
        readyBound();
        var worker = java.util.concurrent.Executors.newSingleThreadExecutor();
        var caller = java.util.concurrent.Executors.newSingleThreadExecutor();
        var entered = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        when(dependency(OrchestratorEngine.class).process(any(), any())).thenAnswer(call -> {
            var run = call.getArgument(1, OrchestrationRun.class);
            return Flux.<AgentEvent>create(sink -> {
                run.start(worker, () -> {
                    run.append("answer"); entered.countDown();
                    try {
                        if (!release.await(5, java.util.concurrent.TimeUnit.SECONDS)) throw new AssertionError("worker timeout");
                    } catch (InterruptedException failure) { throw new AssertionError(failure); }
                });
                sink.next(AgentEvent.done("s")); sink.complete();
            });
        });
        doThrow(new IllegalStateException("synthetic audit failure")).when(dependency(AuditLogService.class))
                .logSync(any(), any(), any(), any(), any(), any(), any(), any());
        var result = caller.submit(() -> service.chat(request(null), 2L, "ip"));
        try {
            assertThat(entered.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            assertThat(result.isDone()).isFalse();
            release.countDown();
            assertThatThrownBy(() -> result.get(5, java.util.concurrent.TimeUnit.SECONDS))
                    .isInstanceOf(java.util.concurrent.ExecutionException.class).hasCauseInstanceOf(BusinessException.class);
            verify(dependency(AiChatMessageRepository.class), times(1)).save(argThat(message -> "assistant".equals(message.getRole())));
            assertThat((Map<?, ?>) ReflectionTestUtils.getField(service, "activeSessionActors")).isEmpty();
        } finally { release.countDown(); worker.shutdownNow(); caller.shutdownNow(); }
    }

    @Test void acceptedGlobalStreamCannotPersistLateAssistantIntoArchivedSession() {
        var session = stored(null);
        User actor = new User(); actor.setUsername("global-user");
        when(users.requireActive(2L)).thenReturn(actor);
        when(dependency(SensitiveDataFilter.class).filter("hello")).thenReturn("hello");
        when(dependency(OrchestratorEngine.class).process(any(), any())).thenAnswer(call -> {
            var run = call.getArgument(1, OrchestrationRun.class);
            run.append("late answer");
            session.setArchivedAt(java.time.LocalDateTime.now());
            return Flux.just(AgentEvent.done("s"));
        });
        service.chatStream(request(null), 2L, "ip").blockLast();
        verify(dependency(AiChatMessageRepository.class), times(2)).saveAndFlush(argThat(message -> "user".equals(message.getRole())));
        verify(dependency(AiChatMessageRepository.class), never()).save(argThat(message -> "assistant".equals(message.getRole())));
        verify(dependency(AuditLogService.class)).logSync(any(), any(), any(), any(), any(), any(), any(), eq("failed"));
        assertThat((Map<?, ?>) ReflectionTestUtils.getField(service, "activeSessionActors")).isEmpty();
    }

    @Test void processDataRechecksLockedSessionAfterInitialGuardAndMessageLookup() {
        var session = stored(null);
        AiChatMessage assistant = new AiChatMessage();
        assistant.setId(7L); assistant.setSessionId("s"); assistant.setRole("assistant");
        when(dependency(AiChatMessageRepository.class).findTopBySessionIdAndRoleOrderByIdDesc("s", "assistant"))
                .thenAnswer(call -> {
                    session.setArchivedAt(java.time.LocalDateTime.now());
                    return java.util.Optional.of(assistant);
                });
        assertThatThrownBy(() -> service.saveProcessData("s", 2L, "late process"))
                .isInstanceOf(BusinessException.class);
        verify(sessions).findByIdForUpdate("s");
        verify(dependency(AiChatMessageRepository.class), never()).findById(anyLong());
        verify(dependency(AiChatMessageRepository.class), never()).save(any());
    }
}
