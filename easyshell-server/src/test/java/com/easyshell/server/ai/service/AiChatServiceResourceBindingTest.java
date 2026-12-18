package com.easyshell.server.ai.service;

import com.easyshell.server.ai.context.SessionMutationLease;
import com.easyshell.server.ai.controller.AiChatController;
import com.easyshell.server.ai.model.dto.AiChatRequest;
import com.easyshell.server.ai.evidence.IncidentReviews;
import com.easyshell.server.ai.orchestrator.ContinuationPayload;
import com.easyshell.server.ai.orchestrator.OrchestratorRequest;
import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.orchestrator.OrchestratorEngine;
import com.easyshell.server.ai.orchestrator.AgentEvent;
import com.easyshell.server.ai.orchestrator.OrchestrationRun;
import com.easyshell.server.ai.resource.*;
import com.easyshell.server.ai.model.entity.AiChatMessage;
import com.easyshell.server.service.AuditLogService;
import com.easyshell.server.service.HostAclService;
import reactor.core.publisher.Flux;
import com.easyshell.server.ai.repository.AiChatMessageRepository;
import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.ai.repository.AiChatSubmissionRepository;
import com.easyshell.server.ai.security.AiSessionAccess;
import com.easyshell.server.ai.security.ChatAdmissionRejection;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.ai.service.stream.ChatRunRecord;
import com.easyshell.server.ai.service.stream.ChatRunRepository;
import com.easyshell.server.ai.service.stream.JdbcChatRunStore;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.easyshell.server.ai.tool.scope.HostSelection;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.hostsecurity.entity.HostSecurityScan;
import com.easyshell.server.hostsecurity.model.FindingScriptRef;
import com.easyshell.server.hostsecurity.model.HostSecurityScanStatus;
import com.easyshell.server.hostsecurity.model.HostSecurityScanType;
import com.easyshell.server.hostsecurity.model.HostSecurityScriptKind;
import com.easyshell.server.hostsecurity.repository.HostSecurityScanRepository;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.security.JwtAuthenticationFilter;
import com.easyshell.server.security.LiteUserAccess;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.lang.reflect.Constructor;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class AiChatServiceResourceBindingTest {
    private static final String CONNECTOR_ID = "0123456789abcdef0123456789abcdef";
    private static final String CONNECTOR = CONNECTOR_ID + ":" + Long.MAX_VALUE;
    private final Map<Class<?>, Object> dependencies = new HashMap<>();
    private final SessionMutationLease leases = spy(new SessionMutationLease());
    private final LiteUserAccess users = mock(LiteUserAccess.class);
    private AiChatService service;
    private AiChatSessionRepository sessions;
    private ChatWaitFixture waiting;
    private final ResourceAgentService resources = mock(ResourceAgentService.class);
    private final com.easyshell.server.repository.ClusterRepository clusters =
            mock(com.easyshell.server.repository.ClusterRepository.class);

    @BeforeEach void setUp() throws Exception {
        dependencies.put(SessionMutationLease.class, leases);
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

    @AfterEach void closeWaitFixture() {
        if (waiting != null) waiting.close();
    }

    @ParameterizedTest
    @CsvSource({"invalid,400", "duplicate,400", "knowledge,400", "skill,400", "mcp,400", "blank,400",
            "incident,400", "connector,400", "attachment,400", "confirmed,409", "redacted,400",
            "disabled,403", "relay,403", "startup,409"})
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
            // A worker treats the objective literally. The missing launch binding rejects this attempt.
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
            "attachment,400", "confirmed,409", "incident,400", "disabled,400",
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
    void aSteerExpectationCannotBecomeANewRun() {
        var input = request(null);
        input.setExpectedRunId("previous-run");
        assertRejectedBeforeReservation(input, 400, false);
    }

    @Test
    void connectorCannotReserveAnImplicitIncidentOrCancelItsWait() {
        var reviews = mock(IncidentReviews.class);
        var continuations = mock(AiChatContinuationService.class);
        ReflectionTestUtils.setField(service, "incidentReviews", reviews);
        ReflectionTestUtils.setField(service, "continuations", continuations);
        var input = connectorRequest();
        waiting = new ChatWaitFixture("s", 2L);
        waiting.jdbc.update("""
                INSERT INTO ai_ops_start(session_id,plan_id,plan_version,incident_id,actor_id,status)
                VALUES('s',1,1,42,2,'WAITING')
                """);
        ReflectionTestUtils.setField(service, "jdbc", waiting.jdbc);
        assertThatThrownBy(() -> service.startRun(input, 2L, "ip"))
                .isInstanceOfSatisfying(ChatAdmissionRejection.class, error -> assertThat(error.getCode()).isEqualTo(400));
        assertThat(waiting.questionState()).isEqualTo("PENDING");
        verifyNoInteractions(reviews);
        verifyNoInteractions(continuations, sessions, dependency(com.easyshell.server.ai.context.SessionMutationLease.class),
                dependency(AiChatMessageRepository.class), dependency(OrchestratorEngine.class));
    }

    @Test void obsoletePlanConfirmationCannotBecomeANewChatRun() {
        var input = request(null);
        input.setPlanConfirmed(true);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> service.chatStream(input, 2L, "ip").blockLast())
                .isInstanceOf(com.easyshell.server.common.exception.BusinessException.class);
        verifyNoInteractions(dependency(OrchestratorEngine.class));
    }

    @Test
    void absentConnectorPreservesLegacyPlainTextAndAttachmentAdmission() {
        readyBound();
        ReflectionTestUtils.setField(service, "legacyWriter", stubWriter());
        when(dependency(OrchestratorEngine.class).process(any(), any())).thenReturn(Flux.empty());
        var input = request(null);
        input.setMessage("@skill:invalid Explain");
        input.setAttachmentIds(List.of("attachment"));
        service.chatStream(input, 2L, "ip").blockLast();
        verify(dependency(com.easyshell.server.ai.attachment.AttachmentService.class), times(2))
                .resolveForChat(List.of("attachment"), "s", 2L);
        var captured = org.mockito.ArgumentCaptor.forClass(OrchestratorRequest.class);
        verify(dependency(OrchestratorEngine.class)).process(captured.capture(), any());
        assertThat(captured.getValue().getConnectorId()).isNull();
        assertThat(captured.getValue().getUserMessage()).isEqualTo(input.getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = {"new", "global", "bound", "empty", "disabled"})
    void authenticatedRelaySurvivesSubmissionWithoutSitePrivilegesOrScopeExpansion(String scenario) throws Exception {
        readyBound();
        if (!"bound".equals(scenario)) stored(null);
        var json = new ObjectMapper();
        var input = json.readValue("""
                {"sessionId":"s","message":"hello","enableTools":true,"interactiveChat":true,
                 "queuedChat":true,"viewerZone":"UTC"}
                """, AiChatRequest.class);
        if ("new".equals(scenario)) {
            input.setSessionId(null);
            rememberNewRoot();
        }
        if ("disabled".equals(scenario)) input.setEnableTools(false);
        if ("empty".equals(scenario)) {
            input.setTargetAgentIds(List.of());
            var context = new AiToolContext(2L, "ip", "s", new AiToolContext.Hosts(new HostSelection(List.of())));
            doReturn(new WorkspaceTargetResolver.Capture(null, context))
                    .when(dependency(WorkspaceTargetResolver.class)).capture(any(), eq(List.of()), eq(2L), eq("ip"));
        }
        var ledger = mock(AiChatSubmissionRepository.class);
        when(ledger.claim(eq(2L), anyString(), anyString(), isNull())).thenReturn(true);
        var submissions = new AiChatSubmissionService(ledger, service, users, json);
        var controller = new AiChatController(service, null, null, submissions);
        var http = new MockHttpServletRequest();
        http.setRemoteAddr("ip");
        http.setAttribute(JwtAuthenticationFilter.ATTR_SESSION_GENERATION, 0L);
        http.addHeader("X-EasyShell-Relay", "mcp");
        var auth = UsernamePasswordAuthenticationToken.authenticated(2L, null, List.of());
        when(dependency(OrchestratorEngine.class).process(any(), any())).thenReturn(Flux.empty());

        var submitted = controller.startRun(input, "relay-submission-001", auth, http).getData();
        service.runEvents(submitted.runId(), 2L, 0).blockLast(java.time.Duration.ofSeconds(5));

        var captured = org.mockito.ArgumentCaptor.forClass(OrchestratorRequest.class);
        verify(dependency(OrchestratorEngine.class)).process(captured.capture(), any());
        var turn = captured.getValue();
        assertThat(turn.getUserId()).isEqualTo(2L);
        assertThat(turn.getSessionId()).isEqualTo(submitted.sessionId());
        assertThat(turn.isRelayChat()).isEqualTo(!"disabled".equals(scenario));
        assertThat(turn.isEnableTools()).isEqualTo(!"disabled".equals(scenario));
        assertThat(turn.isSiteInteractive()).isFalse();
        assertThat(turn.isInteractiveChat()).isFalse();
        assertThat(turn.isInteractiveHostInventory()).isFalse();
        assertThat(turn.getViewerZone()).isNull();
        assertThat(turn.getAdmissionCalendar()).isNull();
        if ("bound".equals(scenario)) {
            assertThat(turn.getToolContext().scope()).isEqualTo(new AiToolContext.Resource(frozen()));
        } else if ("empty".equals(scenario)) {
            assertThat(turn.getToolContext().scope()).isEqualTo(new AiToolContext.Hosts(new HostSelection(List.of())));
        }
    }

    private void rememberNewRoot() {
        when(sessions.save(any())).thenAnswer(call -> {
            var session = call.getArgument(0, AiChatSession.class);
            when(sessions.findById(session.getId())).thenReturn(Optional.of(session));
            return session;
        });
    }

    @Test void relayAdmissionCannotBeReusedForUnkeyedChat() throws Exception {
        var input = new ObjectMapper().readValue("""
                {"message":"hello","enableTools":false,"relayChat":true}
                """, AiChatRequest.class);
        assertThat(input.isRelayChat()).isFalse();
        input.setRelayChat(true);
        input.setEnableTools(true);
        assertThatThrownBy(() -> service.startRun(input, 2L, "ip"))
                .isInstanceOf(ChatAdmissionRejection.class);
        verifyNoInteractions(sessions, dependency(OrchestratorEngine.class));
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
        assertThat(turn.isRelayChat()).isFalse();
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
        when(reviews.reserve(any(), eq(2L), any(), any())).thenReturn(new IncidentReviews.Admission(null, "ops:42", true, "s"));
        when(sessions.saveAndFlush(any())).thenAnswer(call -> {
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
        input.setTargetAgentIds(List.of("untrusted-host"));
        input.setWorkspaceClusterId(42L);
        var started = service.startRun(input, 2L, "ip");
        service.runEvents(started.runId(), 2L, 0).blockLast();
        assertThat(started.sessionId()).startsWith("chat_").isNotEqualTo("s");
        var created = org.mockito.ArgumentCaptor.forClass(AiChatSession.class);
        verify(sessions).saveAndFlush(created.capture());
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
        assertThat(turn.getTargetAgentIds()).isNull();
        verifyNoInteractions(dependency(WorkspaceTargetResolver.class), resources);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void followUpInIndependentReviewReplaysOnlyItsAuthorizedLocalConversation(boolean independent) {
        readyBound();
        var root = stored(null);
        root.setUserId(2L);
        if (independent) root.setReviewIncidentRef("ops:42");
        var reviews = mock(IncidentReviews.class);
        ReflectionTestUtils.setField(service, "incidentReviews", reviews);
        ReflectionTestUtils.setField(service, "chatTurns", mock(ChatTurnService.class));
        when(reviews.reserve(any(), eq(2L), any(), any())).thenReturn(new IncidentReviews.Admission(root, "ops:42", true, null));
        var history = new java.util.ArrayList<AiChatMessage>();
        for (String role : List.of("user", "assistant", "system", "tool")) {
            var row = new AiChatMessage();
            row.setSessionId("s");
            row.setId(100L + history.size());
            row.setRole(role);
            row.setContent("previous " + role);
            history.add(row);
        }
        history.get(1).setProcessData(ChatMessageServerSegments.encodeProcessData(List.of(), true));
        when(dependency(com.easyshell.server.ai.context.ModelHistory.class).excluded(history))
                .thenReturn(java.util.Set.of(101L));
        var projection = dependency(com.easyshell.server.ai.assistant.ReviewHistory.class);
        var detail = ContinuationPayload.historicalContext("authorized detail");
        when(projection.references(history, 2L, "s", "ops:42")).thenReturn(Map.of(100L, List.of(detail)));
        var messages = dependency(AiChatMessageRepository.class);
        when(messages.saveAndFlush(any(AiChatMessage.class))).thenAnswer(call -> {
            var row = call.getArgument(0, AiChatMessage.class);
            if (row.getId() == null) {
                row.setId(110L);
                history.add(row);
            }
            return row;
        });
        when(messages.findBySessionIdOrderByCreatedAtAsc("s")).thenReturn(history);
        var engine = dependency(OrchestratorEngine.class);
        when(engine.process(any(), any())).thenReturn(Flux.empty());
        var input = request(null);
        input.setInteractiveChat(true);
        input.setIncidentRef("ops:42");
        input.setEnableTools(true);
        var started = service.startRun(input, 2L, "ip");
        service.runEvents(started.runId(), 2L, 0).blockLast();
        var captured = org.mockito.ArgumentCaptor.forClass(OrchestratorRequest.class);
        verify(engine).process(captured.capture(), any());
        var texts = captured.getValue().getHistory().stream().map(org.springframework.ai.chat.messages.Message::getText).toList();
        if (independent) assertThat(texts).containsExactly("previous user", detail.getText(), "hello");
        else {
            assertThat(texts).containsExactly("hello");
            verifyNoInteractions(projection);
        }
        verify(reviews).revalidate(root, 2L, "ops:42", true);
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
        when(reviews.reserve(eq(input), eq(2L), any(), any()))
                .thenReturn(new IncidentReviews.Admission(null, "ops:42", true, input.getSessionId()));
        when(sessions.saveAndFlush(any())).thenAnswer(call -> {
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
        user.setId(1L);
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
                ReflectionTestUtils.invokeMethod(service, "resumeMessages", old, row,
                        new ResumeHistory(List.of(user), AiChatService.HistoryScope.BOUND, Map.of(), false));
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
        verifyNoInteractions(dependency(OrchestratorEngine.class));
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
                dependency(OrchestratorEngine.class));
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
                .when(dependency(WorkspaceTargetResolver.class)).revalidateInCurrentTransaction(any(), any());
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
        var runs = mock(AiChatRuns.class);
        ReflectionTestUtils.setField(service, "chatRuns", runs);
        var request = request(null);
        request.setSessionId(null);
        request.setWorkspaceClusterId(workspace);

        service.startRun(request, 2L, "ip");

        var saved = org.mockito.ArgumentCaptor.forClass(AiChatSession.class);
        verify(sessions).save(saved.capture());
        assertThat(saved.getValue().getWorkspaceClusterId()).isEqualTo(workspace);
        assertThat(saved.getValue().getResourceAgentId()).isNull();
        var settings = org.mockito.ArgumentCaptor.forClass(AiChatRuns.DeliverySettings.class);
        verify(runs).startAdmitted(eq(saved.getValue().getId()), any(), any(), any(), any(), settings.capture(), any());
        if (workspace == null) assertThat(settings.getValue().targetAgentIds()).isNull();
        else assertThat(settings.getValue().targetAgentIds()).isEmpty();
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

    @Test void bothAdmissionsRejectAPartialSelectionBeforeReservation() {
        stored(null);
        var input = request(null);
        input.setTargetAgentIds(List.of("allowed", "denied"));
        var acl = dependency(HostAclService.class);
        when(acl.requireActiveGenerations(2L, input.getTargetAgentIds()))
                .thenThrow(BusinessException.coded(403, "HOST_SELECTION_UNAVAILABLE"));
        assertThatThrownBy(() -> service.chatStream(input, 2L, "ip"))
                .isInstanceOfSatisfying(BusinessException.class, error -> assertThat(error.getCode()).isEqualTo(403));
        assertThatThrownBy(() -> service.startRun(input, 2L, "ip"))
                .isInstanceOfSatisfying(ChatAdmissionRejection.class, error -> assertThat(error.getCode()).isEqualTo(403));
        verify(acl, times(2)).requireActiveGenerations(2L, input.getTargetAgentIds());
        verifyNoInteractions(dependency(WorkspaceTargetResolver.class), dependency(AiChatMessageRepository.class),
                dependency(OrchestratorEngine.class));
        verify(sessions, never()).save(any());
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void legacySubscriptionCannotAdoptANewHostGeneration(boolean investigation) {
        var session = stored(null);
        var input = request(null);
        if (investigation) {
            input.setInteractiveChat(true);
            waiting = new ChatWaitFixture("s", 2L);
            waiting.jdbc.update("""
                    INSERT INTO ai_ops_start(session_id,plan_id,plan_version,incident_id,actor_id,status)
                    VALUES('s',1,1,42,2,'COMPLETED')
                    """);
            ReflectionTestUtils.setField(service, "jdbc", waiting.jdbc);
            var reviews = mock(IncidentReviews.class);
            ReflectionTestUtils.setField(service, "incidentReviews", reviews);
            when(reviews.reserve(eq(input), eq(2L), any(), any()))
                    .thenReturn(new IncidentReviews.Admission(session, "ops:42", false, null));
        }
        input.setTargetAgentIds(List.of("a", "b"));
        var acl = dependency(HostAclService.class);
        when(acl.requireActiveGenerations(2L, input.getTargetAgentIds()))
                .thenReturn(Map.of("a", 1L, "b", 2L)).thenReturn(Map.of("a", 1L, "b", 3L));
        var stream = service.chatStream(input, 2L, "ip");
        assertThatThrownBy(stream::blockLast).isInstanceOfSatisfying(ChatAdmissionRejection.class,
                error -> assertThat(error.getCode()).isEqualTo(409));
        verify(acl, times(2)).requireActiveGenerations(2L, input.getTargetAgentIds());
        verifyNoInteractions(dependency(WorkspaceTargetResolver.class), dependency(AiChatMessageRepository.class),
                dependency(OrchestratorEngine.class));
    }

    @Test void captureCannotReplaceAnAdmittedHostWithANewGeneration() {
        var session = stored(null);
        var input = request(null);
        input.setTargetAgentIds(List.of("host"));
        when(dependency(SensitiveDataFilter.class).filter("hello")).thenReturn("hello");
        when(dependency(HostAclService.class).requireActiveGenerations(2L, input.getTargetAgentIds()))
                .thenReturn(Map.of("host", 1L));
        var changed = new ResourceScope("ra", ResourceType.HOST, "host", 2, 2L, "ip",
                List.of(new ResourceScope.HostTarget("host", 2)));
        var context = new AiToolContext(2L, "ip", "s", new AiToolContext.Hosts(new HostSelection(List.of(changed))));
        doReturn(new WorkspaceTargetResolver.Capture(null, context)).when(dependency(WorkspaceTargetResolver.class))
                .capture(session, input.getTargetAgentIds(), 2L, "ip");
        assertThatThrownBy(() -> service.startRun(input, 2L, "ip")).isInstanceOfSatisfying(BusinessException.class,
                error -> assertThat(error.getErrorCode()).isEqualTo("HOST_SELECTION_CHANGED"));
        verifyNoInteractions(dependency(AiChatMessageRepository.class), dependency(OrchestratorEngine.class));
        assertThat(leases.isHeld("s")).isFalse();
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void workspaceUsesUnifiedEngineWithTheExactSelectionAndAttachmentEvenWhenEmpty(boolean empty) {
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
        when(dependency(HostAclService.class).requireActiveGenerations(2L, request.getTargetAgentIds()))
                .thenReturn(empty ? Map.of() : Map.of("a", 1L, "b", 2L));

        service.chat(request, 2L, "ip");

        var engine = org.mockito.ArgumentCaptor.forClass(com.easyshell.server.ai.orchestrator.OrchestratorRequest.class);
        verify(dependency(OrchestratorEngine.class)).process(engine.capture(), any());
        assertThat(engine.getValue().getToolContext()).isSameAs(context);
        verify(dependency(HostAclService.class)).requireActiveGenerations(2L, request.getTargetAgentIds());
        assertThat(engine.getValue().getAgentKey()).isEqualTo("security");
        assertThat(engine.getValue().getTargetAgentIds()).isNull();
        verify(dependency(com.easyshell.server.ai.attachment.AttachmentService.class))
                .resolveForChat(List.of("attachment"), "s", 2L);
        verify(dependency(WorkspaceTargetResolver.class)).revalidateInCurrentTransaction(eq(session), any());
        verify(dependency(WorkspaceTargetResolver.class)).revalidate(eq(session), any());
        assertThat(session.getResourceAgentId()).isNull();
        assertThat(session.getWorkspaceClusterId()).isEqualTo(41L);
        assertThat(dependencies).doesNotContainKey(ChatModelFactory.class);
        assertThat(dependencies).doesNotContainKeys(com.easyshell.server.ai.tool.ScriptExecuteTool.class,
                com.easyshell.server.ai.tool.ClusterManageTool.class);
    }


    @Test void marksSecurityInvestigationSessionsForTheSidebarFilter() {
        AiChatSession normal = new AiChatSession(); normal.setId("normal"); normal.setUserId(1L); normal.setTitle("Normal chat");
        AiChatSession investigation = new AiChatSession(); investigation.setId("scan-session"); investigation.setUserId(1L); investigation.setTitle("Security scan");
        when(sessions.findAll(any(org.springframework.data.domain.Sort.class)))
                .thenReturn(List.of(normal, investigation));
        var business = dependency(ChatBusinessProjection.class);
        when(business.readAll(List.of("normal", "scan-session"))).thenReturn(Map.of(
                "normal", ChatBusinessProjection.View.NONE, "scan-session", new ChatBusinessProjection.View(null, true)));

        assertThat(service.listSessions(2L))
                .extracting(view -> view.getId() + ":" + view.getSecurityInvestigation())
                .containsExactly("normal:false", "scan-session:true");
        verify(business).readAll(List.of("normal", "scan-session"));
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
                dependency(OrchestratorEngine.class));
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
                dependency(OrchestratorEngine.class));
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
        when(scans.sessionBindings("s")).thenReturn(List.of(scan));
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
        when(scans.protectedSession("s")).thenReturn(HostSecurityScanRepository.INVESTIGATION_SESSION);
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
            assertThatThrownBy(() -> service.startRun(input, actor, "ip", (run, sid, origin) -> fail("registered")))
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
        scheduled.setScheduledTaskId(5L);
        scheduled.setOccurrenceId("slot");
        scheduled.setActiveScheduleKey("scheduled_task:5");
        var launch = new ChatLaunch.Investigation(3L, 1L, "s", null,
                new ChatLaunch.Schedule(5, "slot", 1, ScheduleTrigger.TIMER));
        var scans = mock(HostSecurityScanRepository.class);
        when(scans.lockById(3L)).thenReturn(Optional.of(scheduled));
        when(scans.findAllByAiRunId(anyString())).thenReturn(List.of(scheduled));
        when(scans.findByActiveSessionId("s")).thenReturn(Optional.of(scheduled));
        when(scans.protectedSession("s")).thenReturn(HostSecurityScanRepository.INVESTIGATION_SESSION);
        ReflectionTestUtils.setField(service, "sessionAccess", new AiSessionAccess(sessions, users, resources, scans));
        waiting = new ChatWaitFixture("separate", 1L);
        waiting.jdbc.update("INSERT INTO ai_chat_session(id,user_id,title,message_count) VALUES('s',1,'scan',0)");
        waiting.jdbc.update("""
                INSERT INTO host_security_scan(id,scan_type,actor_user_id,ai_session_id,active_session_id,
                    submission_key_digest,request_digest,status,request_snapshot_json,scheduled_task_id,occurrence_id)
                VALUES(3,'SCHEDULED',1,'s','s','a','b','PENDING','{}',5,'slot')
                """);
        ReflectionTestUtils.setField(service, "jdbc", waiting.jdbc);
        var store = waiting.runStore();
        ReflectionTestUtils.setField(service, "chatRuns", new AiChatRuns(store));
        var continuations = mock(AiChatContinuationService.class);
        var turns = spy(waiting.turns);
        ReflectionTestUtils.setField(service, "continuations", continuations);
        ReflectionTestUtils.setField(service, "chatTurns", turns);
        when(dependency(OrchestratorEngine.class).process(any(), any())).thenReturn(Flux.empty());
        assertThatThrownBy(() -> service.startRun(request(null), 1L, "scheduler", (id, sid, origin) -> {
            throw new AssertionError("An address cannot authorize a scheduled run");
        })).isInstanceOf(BusinessException.class).hasMessage("INVESTIGATION_SESSION_PROTECTED");
        assertThatThrownBy(() -> service.startInvestigationRun(request(null),
                new ChatLaunch.Investigation(3L, 1L, "s", null, null), "scheduler", (id, sid) -> {
                    throw new AssertionError("A manual launch cannot claim a scheduled scan");
                })).isInstanceOf(BusinessException.class).hasMessage("SCAN_RUN_BINDING_CONFLICT");
        assertThat(store.latest("s")).isEmpty();
        if (bind) {
            var run = service.startInvestigationRun(request(null), launch, "different-address", (id, sid) -> {
                assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isTrue();
                assertThat(store.find(id).orElseThrow().snapshot().sessionId()).isEqualTo(sid);
                assertThat(waiting.turns.current(sid)).isNull();
                scheduled.setStatus(HostSecurityScanStatus.RUNNING);
                scheduled.setAiRunId(id);
            });
            service.runEvents(run.runId(), 1L, 0).blockLast(java.time.Duration.ofSeconds(5));
            verify(turns).startFollowUp("s", 1L, run.runId());
            assertThat(waiting.turns.current("s").activeRunId()).isEqualTo(run.runId());
            assertThat(scheduled.getAiTurnId()).isEqualTo(waiting.turns.current("s").id());
            verify(scans).saveAndFlush(scheduled);
            verify(dependency(OrchestratorEngine.class)).process(argThat((OrchestratorRequest prepared) ->
                    prepared.getToolContext().links().scan().matches(scheduled)), any());
        } else {
            assertThatThrownBy(() -> service.startInvestigationRun(request(null), launch, "scheduler", (id, sid) ->
                    waiting.jdbc.update("UPDATE ai_chat_session SET title=? WHERE id=?", id, sid)))
                    .isInstanceOf(BusinessException.class).hasMessage("SCAN_RUN_BINDING_CONFLICT");
            assertThat(store.latest("s")).isEmpty();
            assertThat(waiting.jdbc.queryForObject("SELECT title FROM ai_chat_session WHERE id='s'", String.class))
                    .isEqualTo("scan");
            verifyNoInteractions(turns, dependency(OrchestratorEngine.class));
        }
        assertThat(waiting.questionState()).isEqualTo("PENDING");
        verifyNoInteractions(continuations);
    }

    @Test void operationsBindingRollbackCannotLeaveARunTurnOrEvent() {
        stored(null);
        when(users.requireActive(1L)).thenReturn(new User());
        when(dependency(SensitiveDataFilter.class).filter("hello")).thenReturn("hello");
        waiting = new ChatWaitFixture("separate", 1L);
        waiting.jdbc.update("INSERT INTO ai_chat_session(id,user_id,title,message_count) VALUES('s',1,'ops',0)");
        waiting.jdbc.update("""
                INSERT INTO ai_ops_start(session_id,plan_id,plan_version,actor_id,status,trigger_kind,requested_by)
                VALUES('s',1,1,1,'STARTING','MANUAL_RUN',1)
                """);
        ReflectionTestUtils.setField(service, "jdbc", waiting.jdbc);
        var store = waiting.runStore();
        var events = mock(ApplicationEventPublisher.class);
        ReflectionTestUtils.setField(waiting.turns, "events", events);
        ReflectionTestUtils.setField(service, "chatRuns", new AiChatRuns(store));
        ReflectionTestUtils.setField(service, "chatTurns", waiting.turns);
        ReflectionTestUtils.setField(service, "continuations", waiting.continuations);
        assertThatThrownBy(() -> service.startOperationsRun(request(null), 1L, "ai-ops", (run, session) ->
                waiting.transaction.executeWithoutResult(tx -> {
                    assertThat(tx.isNewTransaction()).isFalse();
                    assertThat(store.find(run).orElseThrow().snapshot().sessionId()).isEqualTo(session);
                    assertThat(waiting.jdbc.update("UPDATE ai_ops_start SET status='RUNNING',run_id=? WHERE session_id=?",
                            run, session)).isOne();
                    waiting.jdbc.update("UPDATE ai_chat_session SET title=? WHERE id=?", run, session);
                    tx.setRollbackOnly();
                }))).isInstanceOf(IllegalStateException.class);
        assertThat(waiting.jdbc.queryForObject("SELECT title FROM ai_chat_session WHERE id='s'", String.class))
                .isEqualTo("ops");
        assertThat(store.latest("s")).isEmpty();
        assertThat(waiting.jdbc.queryForObject("SELECT status FROM ai_ops_start WHERE session_id='s'", String.class))
                .isEqualTo("STARTING");
        assertThat(waiting.turns.current("s")).isNull();
        verifyNoInteractions(events, dependency(HumanTurnProof.class), dependency(OrchestratorEngine.class));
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
                    dependency(OrchestratorEngine.class));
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
        waiting = new ChatWaitFixture("s", 2L);
        ReflectionTestUtils.setField(service, "continuations", waiting.continuations);
        ReflectionTestUtils.setField(service, "chatTurns", waiting.turns);
        ReflectionTestUtils.setField(service, "chatRuns", new AiChatRuns(waiting.runStore()));
        var engine = dependency(OrchestratorEngine.class);
        var input = request(null);
        assertThatThrownBy(() -> service.chat(input, 2L, "ip")).isInstanceOf(ChatAdmissionRejection.class);
        assertThatThrownBy(() -> service.chatStream(input, 2L, "ip")).isInstanceOf(ChatAdmissionRejection.class);
        assertThatThrownBy(() -> service.startRun(input, 2L, "ip", (r, s, origin) -> fail("Unexpected binding")))
                .isInstanceOf(ChatAdmissionRejection.class);
        assertThat(waiting.questionState()).isEqualTo("PENDING");
        input.setCancelQuestion(ChatWaitFixture.CONSENT);
        assertThatThrownBy(() -> service.chat(input, 2L, "ip")).isInstanceOf(ChatAdmissionRejection.class);
        assertThat(waiting.questionState()).isEqualTo("PENDING");
        var failure = new IllegalStateException("Binding failed");
        assertThatThrownBy(() -> service.startRun(input, 2L, "ip", (runId, sessionId, origin) -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isTrue();
            assertThat(waiting.questionState()).isEqualTo("PENDING");
            verifyNoInteractions(engine);
            throw failure;
        })).isSameAs(failure);
        assertThat(waiting.questionState()).isEqualTo("PENDING");
        assertThat(waiting.continuations.find("c1").state()).isEqualTo("WAITING");
        assertThat(waiting.runStore().latest("s")).isEmpty();
        verifyNoInteractions(engine);

        when(engine.process(any(), any())).thenAnswer(call -> {
            assertThat(waiting.questionState()).isEqualTo("CANCELLED");
            return Flux.empty();
        });
        var run = service.startRun(input, 2L, "ip", (runId, sessionId, origin) -> {
            assertThat(origin).isNull();
            assertThat(sessionId).isEqualTo("s");
            assertThat(waiting.questionState()).isEqualTo("PENDING");
        });
        service.runEvents(run.runId(), 2L, 0).blockLast(java.time.Duration.ofSeconds(5));
        assertThat(waiting.continuations.find("c1").state()).isEqualTo("CANCELLED");
        assertThat(waiting.turns.current("s").activeRunId()).isEqualTo(run.runId());
        verify(engine).process(any(), any());
    }

    @ParameterizedTest @ValueSource(strings = {"accepted", "stale-host", "changed-kind", "changed-first-run", "changed-actor"})
    void generationOwnsOnlyItsFirstTurnAndRechecksTheBindingBeforeSubscription(String scenario) throws Exception {
        waiting = new ChatWaitFixture("s", 2L);
        var db = waiting.jdbc;
        db.update("INSERT INTO host_identity(agent_id,generation,active) VALUES('h1',2,1)");
        db.update("INSERT INTO agent(id,status,hostname,ip) VALUES('h1',1,'host','192.0.2.1')");
        db.update("""
                INSERT INTO host_security_finding(id,fingerprint,agent_id,generation,severity,type,confidence,title,
                    first_seen_at,last_seen_at,created_by)
                VALUES(42,'fingerprint','h1',2,'HIGH','EXPOSURE','LIKELY','private',NOW(),NOW(),2)
                """);
        var ref = new FindingScriptRef(42, "h1", "stale-host".equals(scenario) ? 1 : 2, HostSecurityScriptKind.VERIFY, 2);
        when(users.requireActive(2L)).thenReturn(new User());
        ReflectionTestUtils.setField(service, "jdbc", db);
        ReflectionTestUtils.setField(service, "chatTurns", waiting.turns);
        ReflectionTestUtils.setField(service, "continuations", waiting.continuations);
        var engine = dependency(OrchestratorEngine.class);
        when(engine.process(any(), any())).thenReturn(Flux.empty());
        when(sessions.saveAndFlush(any())).thenAnswer(call -> {
            var root = call.getArgument(0, AiChatSession.class);
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isTrue();
            db.update("INSERT INTO ai_chat_session(id,user_id,title,message_count) VALUES(?,?,'generation',0)",
                    root.getId(), root.getUserId());
            when(sessions.findById(root.getId())).thenReturn(Optional.of(root));
            return root;
        });
        ReflectionTestUtils.setField(service, "chatRuns", new AiChatRuns(waiting.runStore()) {
            @Override void scheduleSubscription(Runnable task) {
                assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
                if ("changed-kind".equals(scenario)) db.update("UPDATE host_security_script_generation SET kind='REMEDIATE'");
                if ("changed-actor".equals(scenario)) db.update("UPDATE host_security_script_generation SET actor_id=3");
                if ("changed-first-run".equals(scenario)) db.update("UPDATE host_security_script_generation SET first_run_id='origin'");
                task.run();
            }
        });
        var json = new ObjectMapper();
        var submissions = new AiChatSubmissionService(new AiChatSubmissionRepository(db, waiting.manager), service, users, json);
        String key = "generation-submission";
        if ("stale-host".equals(scenario)) {
            assertThatThrownBy(() -> submissions.submitGeneration(ref, key, "ip")).isInstanceOf(ChatAdmissionRejection.class);
            assertThat(db.queryForList("SELECT id FROM ai_chat_session", String.class)).containsExactly("s");
            assertThat(db.queryForObject("SELECT COUNT(*) FROM ai_chat_run_snapshot", Integer.class)).isZero();
            assertThat(db.queryForObject("SELECT COUNT(*) FROM ai_chat_run_attempt", Integer.class)).isOne();
            assertThat(db.queryForObject("SELECT COUNT(*) FROM ai_chat_submission", Integer.class)).isZero();
            verifyNoInteractions(engine, dependency(AiChatMessageRepository.class));
            return;
        }
        var result = submissions.submitGeneration(ref, key, "ip");
        assertThat(result.status()).isEqualTo("ASSOCIATED");
        verifyNoInteractions(dependency(SessionTitleService.class), dependency(HumanTurnProof.class));
        assertThat(db.queryForList("""
                SELECT i.input_kind FROM ai_chat_input i JOIN ai_chat_submission s ON s.run_id=i.run_id
                WHERE i.session_id=? AND i.run_id=? AND i.requested_by=2 AND i.source_ref='42'
                """, String.class, result.sessionId(), result.runId())).containsExactly("FINDING_GENERATION");
        assertThat(db.queryForList("SELECT s.id FROM ai_chat_session s WHERE s.id=?" + ChatSessionLinks.UNMANAGED,
                String.class, result.sessionId())).isEmpty();
        var ordinary = request(null);
        ordinary.setSessionId(result.sessionId());
        assertThatThrownBy(() -> service.startRun(ordinary, 2L, "ip")).isInstanceOf(ChatAdmissionRejection.class);
        if ("accepted".equals(scenario)) {
            var captured = org.mockito.ArgumentCaptor.forClass(OrchestratorRequest.class);
            verify(engine).process(captured.capture(), any());
            var turn = captured.getValue();
            assertThat(turn.getToolContext().links().generation()).isEqualTo(ref);
            assertThat(json.readValue(json.writeValueAsBytes(turn.getToolContext().links()), ChatSessionLinks.class))
                    .isEqualTo(ChatSessionLinks.forGeneration(ref));
            assertThat(turn.getTargetAgentIds()).isNull();
            assertThat(turn.getAgentKey()).isNull();
            assertThat(turn.isEnableTools()).isTrue();
            assertThat(turn.getExecutionMode()).isEqualTo(com.easyshell.server.ai.context.ChatExecutionMode.BUILD);
            assertThat(turn.getHistory()).hasSize(1);
            assertThat(json.readTree(turn.getUserMessage())).isEqualTo(json.readTree(
                    "{\"task\":\"GENERATE_FINDING_SCRIPT\",\"findingId\":42,\"kind\":\"VERIFY\"}"));
            db.update("UPDATE ai_chat_session SET review_incident_ref='ops:42' WHERE id=?", result.sessionId());
            assertThatThrownBy(() -> ChatSessionLinks.read(db, result.sessionId())).isInstanceOf(ChatAdmissionRejection.class);
        } else verifyNoInteractions(engine);
    }

    @ParameterizedTest @ValueSource(strings = {"accepted", "lost-ack", "rollback", "changed-origin"})
    void aReviewReceiptAndItsNewRootCommitTogetherWithoutTouchingTheOriginalWait(String scenario) {
        waiting = new ChatWaitFixture("s", 2L);
        var db = waiting.jdbc;
        db.update("""
                INSERT INTO ai_ops_start(session_id,plan_id,plan_version,incident_id,actor_id,status,run_id)
                VALUES('s',1,1,42,2,'WAITING','origin')
                """);
        when(users.requireActive(2L)).thenReturn(new User());
        when(dependency(SensitiveDataFilter.class).filter("hello")).thenReturn("hello");
        var records = mock(com.easyshell.server.ai.activity.SiteRecords.class);
        when(records.read(2L, "ops:42")).thenReturn(Map.of("ref", "ops:42"));
        var reviews = new IncidentReviews(users, records, mock(com.easyshell.server.ai.ops.AiOpsIncidentContext.class),
                leases, sessions, new AiChatQueueRepository(db), db, waiting.transaction);
        ReflectionTestUtils.setField(service, "incidentReviews", reviews);
        ReflectionTestUtils.setField(service, "jdbc", db);
        ReflectionTestUtils.setField(service, "chatTurns", waiting.turns);
        ReflectionTestUtils.setField(service, "continuations", waiting.continuations);
        var engine = dependency(OrchestratorEngine.class);
        when(engine.process(any(), any())).thenReturn(Flux.empty());
        when(sessions.saveAndFlush(any())).thenAnswer(call -> {
            var root = call.getArgument(0, AiChatSession.class);
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isTrue();
            db.update("""
                    INSERT INTO ai_chat_session(id,user_id,title,message_count,review_incident_ref)
                    VALUES(?,?,'review',0,?)
                    """, root.getId(), root.getUserId(), root.getReviewIncidentRef());
            when(sessions.findById(root.getId())).thenReturn(Optional.of(root));
            return root;
        });
        var json = new ObjectMapper();
        var store = new JdbcChatRunStore(new ChatRunRepository(db), json, waiting.manager) {
            @Override public boolean admit(ChatRunRecord record, BooleanSupplier register) {
                if ("changed-origin".equals(scenario)) db.update("UPDATE ai_ops_start SET incident_id=43");
                var committed = super.admit(record, () -> {
                    assertThat(register.getAsBoolean()).isTrue();
                    assertThat(db.queryForList("""
                            SELECT s.review_from_session_id FROM ai_chat_submission s
                            JOIN ai_chat_session c ON c.id=s.session_id AND c.user_id=s.user_id
                            JOIN ai_chat_run_snapshot r ON r.session_id=c.id AND r.run_id=s.run_id
                            JOIN ai_chat_turn t ON t.session_id=c.id AND t.active_run_id=r.run_id
                            WHERE c.review_incident_ref='ops:42' AND s.state='ASSOCIATED' AND s.run_id=?
                            """, String.class, record.snapshot().runId())).containsExactly("s");
                    return !"rollback".equals(scenario);
                });
                if ("lost-ack".equals(scenario)) throw new IllegalStateException("Commit acknowledgement lost");
                return committed;
            }
        };
        ReflectionTestUtils.setField(service, "chatRuns", new AiChatRuns(store) {
            @Override void scheduleSubscription(Runnable task) {
                assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
                task.run();
            }
        });
        var submissions = new AiChatSubmissionService(new AiChatSubmissionRepository(db, waiting.manager), service, users, json);
        var input = request(null);
        input.setInteractiveChat(true);
        input.setEnableTools(true);
        String key = "review-original-wait";
        if ("changed-origin".equals(scenario)) {
            assertThatThrownBy(() -> submissions.submit(input, 2L, key, "ip")).isInstanceOf(ChatAdmissionRejection.class);
            assertThat(db.queryForObject("SELECT COUNT(*) FROM ai_chat_submission", Integer.class)).isZero();
        } else {
            var first = submissions.submit(input, 2L, key, "ip");
            if ("rollback".equals(scenario)) {
                assertThat(first.status()).isEqualTo("UNKNOWN");
                assertThat(first.reviewFork()).isNull();
                assertThat(submissions.lookup(2L, key)).isEqualTo(first);
            } else {
                assertThat(first.status()).isEqualTo("ASSOCIATED");
                assertThat(first.sessionId()).isNotBlank().isNotEqualTo("s");
                assertThat(first.reviewFork()).isEqualTo(new AiChatSubmissionService.ReviewFork("s", first.sessionId(), first.runId(), "ops:42"));
                db.update("DELETE FROM ai_ops_start");
                var restarted = new AiChatSubmissionService(new AiChatSubmissionRepository(db, waiting.manager), service, users, json);
                assertThat(restarted.lookup(2L, key).reviewFork()).isEqualTo(first.reviewFork());
                assertThat(restarted.abandon(2L, key).reviewFork()).isEqualTo(first.reviewFork());
                assertThat(restarted.retire(2L, key).reviewFork()).isEqualTo(first.reviewFork());
                assertThat(restarted.submit(input, 2L, key, "another-ip").reviewFork()).isEqualTo(first.reviewFork());
                assertThatThrownBy(() -> restarted.lookup(3L, key)).isInstanceOf(BusinessException.class);
                assertThat(store.find(first.runId())).isPresent();
            }
        }
        if ("accepted".equals(scenario)) verify(engine).process(argThat(turn -> turn.isReviewOnly()
                && turn.getExecutionMode() == com.easyshell.server.ai.context.ChatExecutionMode.PLAN), any());
        else verifyNoInteractions(engine);
        if ("rollback".equals(scenario) || "changed-origin".equals(scenario)) {
            assertThat(db.queryForList("SELECT id FROM ai_chat_session", String.class)).containsExactly("s");
            assertThat(db.queryForObject("SELECT COUNT(*) FROM ai_chat_run_snapshot", Integer.class)).isZero();
            assertThat(db.queryForObject("SELECT COUNT(*) FROM ai_chat_run_attempt", Integer.class)).isOne();
        }
        assertThat(waiting.questionState()).isEqualTo("PENDING");
        assertThat(waiting.continuations.find("c1").state()).isEqualTo("WAITING");
        assertThat(waiting.turns.current("s").activeRunId()).isEqualTo("origin");
        verify(sessions).saveAndFlush(any());
    }

    @ParameterizedTest @ValueSource(strings = {"rollback", "lost-ack", "scheduler"})
    void admissionFailuresCannotSplitTheReceiptWaitAttemptAndSnapshot(String fault) {
        stored(null);
        when(users.requireActive(2L)).thenReturn(new User());
        when(dependency(SensitiveDataFilter.class).filter("hello")).thenReturn("hello");
        waiting = new ChatWaitFixture("s", 2L);
        var json = new ObjectMapper();
        var notices = mock(ChatNotificationService.class);
        var events = mock(ApplicationEventPublisher.class);
        var proof = dependency(HumanTurnProof.class);
        var messages = dependency(AiChatMessageRepository.class);
        doAnswer(call -> {
            AiChatMessage message = call.getArgument(0);
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isTrue();
            if (message.getId() == null) {
                waiting.jdbc.update("INSERT INTO ai_chat_message(id,session_id,role,content) VALUES(55,?,?,?)",
                        message.getSessionId(), message.getRole(), message.getContent());
                message.setId(55L);
            } else {
                assertThat(waiting.jdbc.update("UPDATE ai_chat_message SET process_data=? WHERE id=?",
                        message.getProcessData(), message.getId())).isOne();
            }
            return message;
        }).when(messages).saveAndFlush(any(AiChatMessage.class));
        String inputs = "SELECT content FROM ai_chat_message WHERE session_id='s' AND role='user' "
                + "AND process_data='{\"executionMode\":\"BUILD\"}'";
        ReflectionTestUtils.setField(service, "jdbc", waiting.jdbc);
        ReflectionTestUtils.setField(waiting.turns, "events", events);
        ReflectionTestUtils.setField(waiting.continuations, "notifications", notices);
        ReflectionTestUtils.setField(service, "continuations", waiting.continuations);
        ReflectionTestUtils.setField(service, "chatTurns", waiting.turns);
        var store = new JdbcChatRunStore(new ChatRunRepository(waiting.jdbc), json, waiting.manager) {
            @Override public boolean admit(ChatRunRecord record, BooleanSupplier register) {
                boolean committed = super.admit(record, () -> {
                    assertThat(register.getAsBoolean()).isTrue();
                    assertThat(waiting.questionState()).isEqualTo("CANCELLED");
                    assertThat(waiting.turns.current("s").activeRunId()).isEqualTo(record.snapshot().runId());
                    assertThat(waiting.jdbc.queryForObject("SELECT state FROM ai_chat_submission", String.class))
                            .isEqualTo("ASSOCIATED");
                    assertThat(waiting.jdbc.queryForList(inputs, String.class)).containsExactly("hello");
                    assertThat(waiting.jdbc.queryForList("""
                            SELECT i.run_id FROM ai_chat_input i JOIN ai_chat_message m ON i.message_id=m.id
                            JOIN ai_chat_run_attempt a ON a.run_id=i.run_id AND a.session_id=m.session_id
                            WHERE i.session_id=m.session_id AND i.delivery='DIRECT' AND i.input_kind='CHAT'
                              AND i.requested_by=2 AND i.execution_user_id=2 AND m.content='hello'
                            """, String.class)).containsExactly(record.snapshot().runId());
                    verifyNoInteractions(notices, events, proof, dependency(ChatWorkStateService.class));
                    return !"rollback".equals(fault);
                });
                if ("lost-ack".equals(fault)) throw new IllegalStateException("Commit acknowledgement lost");
                return committed;
            }
        };
        var runs = new AiChatRuns(store) {
            @Override void scheduleSubscription(Runnable task) {
                assertThat(fault).isEqualTo("scheduler");
                assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
                verify(notices).resolveRequest("q1");
                verify(events, times(2)).publishEvent(any(ChatTurnChangedEvent.class));
                verify(proof).register(any(), eq(2L), eq("s"), anyString(), any());
                throw new RejectedExecutionException();
            }
        };
        ReflectionTestUtils.setField(service, "chatRuns", runs);
        var ledger = new AiChatSubmissionRepository(waiting.jdbc, waiting.manager);
        var submissions = new AiChatSubmissionService(ledger, service, users, json);
        var input = request(null);
        input.setCancelQuestion(ChatWaitFixture.CONSENT);
        String key = "test-message-admission-1";
        var receipt = submissions.submit(input, 2L, key, "ip", (run, session) -> {
            // Scan retry binding requires the exact snapshot and ledger before the next attempt exists.
            assertThat(waiting.jdbc.queryForList("""
                    SELECT r.run_id FROM ai_chat_run_snapshot r
                    JOIN ai_chat_submission s ON s.run_id=r.run_id AND s.session_id=r.session_id
                    WHERE r.session_id=? AND r.status='RUNNING' AND r.finished=FALSE
                      AND s.user_id=2 AND s.state='ASSOCIATED'
                    """, String.class, session)).containsExactly(run);
            assertThat(waiting.turns.current(session).activeRunId()).isEqualTo("origin");
        });
        var replay = submissions.submit(input, 2L, key, "ip");
        assertThat(replay.runId()).isEqualTo(receipt.runId());
        assertThat(replay.status()).isEqualTo(receipt.status());
        verify(messages, times(2)).saveAndFlush(any(AiChatMessage.class));
        verifyNoMoreInteractions(messages);
        verifyNoInteractions(dependency(OrchestratorEngine.class));
        verify(proof, never()).bind(any(), any(), any());
        if (!"scheduler".equals(fault)) verifyNoInteractions(notices, events, proof);
        assertThat(waiting.jdbc.queryForList("SELECT input_kind FROM ai_chat_input ORDER BY id", String.class))
                .containsExactlyElementsOf("rollback".equals(fault) ? List.of() : List.of("ASK", "CHAT"));
        if ("rollback".equals(fault)) {
            assertThat(receipt.status()).isEqualTo("UNKNOWN");
            assertThat(waiting.jdbc.queryForObject("SELECT COUNT(*) FROM ai_chat_message", Integer.class)).isZero();
            assertThat(store.latest("s")).isEmpty();
            assertThat(waiting.questionState()).isEqualTo("PENDING");
            assertThat(waiting.continuations.find("c1").payloadJson()).isEqualTo("private");
            assertThat(waiting.turns.current("s").activeRunId()).isEqualTo("origin");
            assertThat(waiting.jdbc.queryForObject("SELECT COUNT(*) FROM ai_chat_run_attempt", Integer.class)).isOne();
        } else {
            assertThat(receipt.status()).isEqualTo("ASSOCIATED");
            assertThat(waiting.jdbc.queryForList(inputs, String.class)).containsExactly("hello");
            assertThat(store.find(receipt.runId()).orElseThrow().snapshot().status()).isEqualTo("INTERRUPTED");
            assertThat(waiting.questionState()).isEqualTo("CANCELLED");
            assertThat(waiting.continuations.find("c1").payloadJson()).isNull();
            waiting.turns.reconcile();
            var turn = waiting.turns.current("s");
            assertThat(turn.lastError()).isEqualTo("INTERRUPTED");
            assertThat(waiting.turns.attempts(turn.id())).singleElement().satisfies(attempt -> {
                assertThat(attempt.runId()).isEqualTo(receipt.runId());
                assertThat(attempt.status()).isEqualTo("FAILED");
            });
        }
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
        verifyNoInteractions(dependency(AiChatMessageRepository.class), dependency(OrchestratorEngine.class));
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
        when(resources.requireConversationScopeInCurrentTransaction(frozen())).thenReturn(frozen());
        when(dependency(SensitiveDataFilter.class).filter(anyString())).thenAnswer(call -> call.getArgument(0));
    }

    private void forbidGlobalInteractions() {
        assertThat(dependencies).doesNotContainKeys(com.easyshell.server.ai.agent.AgentDefinitionRepository.class,
                com.easyshell.server.ai.tool.ScriptExecuteTool.class, com.easyshell.server.ai.agent.DelegateTaskTool.class);
        verifyNoInteractions(dependency(com.easyshell.server.ai.memory.SessionSummarizer.class));
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void boundSyncAndStreamKeepValidHistoryAndFinalizeTheRunOnce(boolean sync) {
        readyBound();
        var filter = new SensitiveDataFilter();
        when(dependency(SensitiveDataFilter.class).filter(anyString())).thenAnswer(call -> filter.filter(call.getArgument(0)));
        AiChatMessage system = new AiChatMessage(); system.setRole("system"); system.setContent("global system");
        AiChatMessage tool = new AiChatMessage(); tool.setRole("tool"); tool.setContent("tool data");
        AiChatMessage user = new AiChatMessage(); user.setRole("user"); user.setContent("hello");
        AiChatMessage assistant = new AiChatMessage(); assistant.setRole("assistant"); assistant.setContent("old answer password=history-secret");
        when(dependency(AiChatMessageRepository.class).findBySessionIdOrderByCreatedAtAsc("s"))
                .thenReturn(List.of(system, tool, user, assistant));
        when(dependency(OrchestratorEngine.class).process(any(), any())).thenAnswer(call -> {
            var request = call.getArgument(0, com.easyshell.server.ai.orchestrator.OrchestratorRequest.class);
            assertThat(request.getHistory()).extracting(org.springframework.ai.chat.messages.Message::getText)
                    .containsSubsequence("hello", "old answer password=***").doesNotContain("global system", "tool data");
            assertThat(request.getHistory().toString()).doesNotContain("history-secret");
            assertThat(assistant.getContent()).isEqualTo("old answer password=history-secret");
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
                dependency(OrchestratorEngine.class), resources);
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void staleScopeAtSubscriptionOrInsideLeaseCannotWriteMessages(boolean insideLease) {
        readyBound();
        if (insideLease) when(resources.requireConversationScopeInCurrentTransaction(frozen()))
                .thenThrow(new BusinessException(409, "Stale"));
        else when(resources.revalidateReadScope(frozen())).thenThrow(new BusinessException(409, "Stale"));
        var stream = service.chatStream(request(null), 2L, "ip");
        assertThatThrownBy(stream::blockLast).isInstanceOf(BusinessException.class);
        verifyNoInteractions(dependency(AiChatMessageRepository.class), dependency(OrchestratorEngine.class));
        forbidGlobalInteractions();
        assertThat(leases.isHeld("s")).isFalse();
    }

    @Test void subscriptionChecksLatestDomainQualificationWithoutClaimingPropertyHotReload() {
        readyBound();
        var stream = service.chatStream(request(null), 2L, "ip");
        when(resources.readForUserId("resource-1", 2L, "ip")).thenReturn(resolution(false));
        assertThatThrownBy(() -> stream.blockLast(java.time.Duration.ofSeconds(3))).isInstanceOf(BusinessException.class);
        verifyNoInteractions(dependency(AiChatMessageRepository.class), dependency(OrchestratorEngine.class));
        var runs = (AiChatRuns) ReflectionTestUtils.getField(service, "chatRuns");
        // Admission became invalid before a run was registered; no synthetic failed run is created.
        assertThat(runs.latest("s")).isNull();
        assertThat(leases.isHeld("s")).isFalse();
        verify(leases, never()).acquire(anyString());
    }

    @Test void leaseChecksQualificationAgainBeforeSavingUserMessage() {
        readyBound();
        when(resources.requireConversationScopeInCurrentTransaction(frozen()))
                .thenThrow(new BusinessException(409, "Resource conversation unavailable"));
        var stream = service.chatStream(request(null), 2L, "ip");
        assertThatThrownBy(stream::blockLast).isInstanceOf(BusinessException.class);
        verifyNoInteractions(dependency(AiChatMessageRepository.class), dependency(OrchestratorEngine.class));
        verify(dependency(AuditLogService.class)).logSync(any(), any(), any(), any(), any(), any(), any(), eq("failed"));
        assertThat(leases.isHeld("s")).isFalse();
    }

    @Test void revokedAfterCommitKeepsTheInputButCannotRunTheModel() {
        readyBound();
        var registry = new AiChatRuns() {
            @Override void scheduleSubscription(Runnable task) {
                verify(dependency(AiChatMessageRepository.class), times(2))
                        .saveAndFlush(argThat(message -> "user".equals(message.getRole())));
                when(resources.readForUserId("resource-1", 2L, "ip")).thenReturn(resolution(false));
                task.run();
            }
        };
        ReflectionTestUtils.setField(service, "chatRuns", registry);
        assertThatThrownBy(() -> service.chat(request(null), 2L, "ip"))
                .isInstanceOfSatisfying(BusinessException.class, error -> assertThat(error.getCode()).isEqualTo(502));
        assertThat(registry.latest("s").status()).isEqualTo("FAILED");
        verify(dependency(HumanTurnProof.class), never()).bind(any(), any(), any());
        verifyNoInteractions(dependency(OrchestratorEngine.class));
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
        verifyNoInteractions(resources);
    }

    @Test void assemblingBoundStreamWithoutSubscriptionDoesNotPersistOrExecute() {
        readyBound();
        service.chatStream(request(null), 2L, "ip");
        verifyNoInteractions(dependency(AiChatMessageRepository.class),
                dependency(OrchestratorEngine.class), dependency(AuditLogService.class));
    }

    @Test void existingSessionLeaseRejectsBothBoundTransportsBeforePersistence() {
        readyBound();
        try (var existing = leases.acquire("s")) {
            assertThatThrownBy(() -> service.chatStream(request(null), 2L, "ip").blockLast())
                    .isInstanceOf(BusinessException.class);
            assertThatThrownBy(() -> service.chat(request(null), 2L, "ip")).isInstanceOf(BusinessException.class);
            verifyNoInteractions(dependency(AiChatMessageRepository.class),
                    dependency(OrchestratorEngine.class), dependency(AuditLogService.class));
            assertThat(leases.isHeld("s")).isTrue();
        }
        assertThat(leases.isHeld("s")).isFalse();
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
        verifyNoInteractions(dependency(AiChatMessageRepository.class), dependency(OrchestratorEngine.class));
        verify(dependency(AuditLogService.class), times(1)).logSync(eq(2L), eq("other-user"), eq("AI_CHAT"),
                any(), eq("s"), any(), eq("ip"), eq("failed"));
        assertThat(leases.isHeld("s")).isFalse();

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
            assertThat(leases.isHeld("s")).isTrue();
            assertThatThrownBy(() -> service.chat(request(null), 2L, "ip")).isInstanceOf(BusinessException.class);
            verify(dependency(AiChatMessageRepository.class), never()).save(argThat(message -> "assistant".equals(message.getRole())));
            release.countDown();
            worker.submit(() -> {}).get(5, java.util.concurrent.TimeUnit.SECONDS);
            assertThat(leases.isHeld("s")).isFalse();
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
            assertThat(leases.isHeld("s")).isFalse();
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
        assertThat(leases.isHeld("s")).isFalse();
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
