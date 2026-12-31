package com.easyshell.server.ai.tool.scope;

import com.easyshell.server.ai.resource.*;
import com.easyshell.server.ai.orchestrator.OrchestrationRun;
import com.easyshell.server.ai.ops.OpsStartOrigin;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.ai.service.ChatSessionLinks;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.hostsecurity.service.HostSecurityDispatchEvidence;
import com.easyshell.server.model.dto.*;
import com.easyshell.server.model.entity.*;
import com.easyshell.server.model.vo.TaskDetailVO;
import com.easyshell.server.repository.TaskAccessQueryRepository;
import com.easyshell.server.repository.TaskTargetSnapshotRepository;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.service.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.*;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.tool.ToolCallback;

import java.util.*;
import java.util.function.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ScopedOperationToolFactoryTest {
    private final ScopeRevalidator revalidator = mock(ScopeRevalidator.class);
    private final TaskService tasks = mock(TaskService.class);
    private final TaskAccessQueryRepository reads = mock(TaskAccessQueryRepository.class);
    private final TaskTargetSnapshotRepository snapshots = mock(TaskTargetSnapshotRepository.class);
    private final ScopedOperationCallStore calls = mock(ScopedOperationCallStore.class);
    private final ResourceScope scope = new ResourceScope("resource", ResourceType.HOST, "host", 5L,
            7L, "ip", List.of(new ResourceScope.HostTarget("host", 5L)));
    private final AiToolContext context = new AiToolContext(7L, "ip", "session", new AiToolContext.Resource(scope));
    private final ScopedOperationToolFactory factory = new ScopedOperationToolFactory(
            new ScopedToolAccess(mock(LiteUserAccess.class), revalidator), tasks, reads, snapshots, calls,
            new ObjectMapper(), new SensitiveDataFilter());

    @BeforeEach void setup() {
        when(revalidator.revalidateReadScopes(any())).thenAnswer(call -> call.getArgument(0));
        when(calls.execute(anyString(), anyString(), any(), any())).thenAnswer(call -> {
            try { return call.<Supplier<String>>getArgument(2).get(); }
            catch (BusinessException denied) {
                if (denied.getCode() != 449) throw denied;
                return call.<Function<BusinessException, String>>getArgument(3).apply(denied);
            }
        });
    }

    @Test void registersOnlyScopedOperationsAndRejectsGlobalContext() {
        assertEquals(Set.of("executeScript", "getTaskDetail", "getTaskStatus", "getTaskOutput"), Arrays.stream(factory.callbacks(context))
                .map(c -> c.getToolDefinition().name()).collect(java.util.stream.Collectors.toSet()));
        assertThrows(BusinessException.class, () -> factory.callbacks(new AiToolContext(7L, "ip", "session", new AiToolContext.Global())));
    }

    @Test void planRegistersOnlyTaskReadsAndDoesNotTouchDispatchOrConfirmationLedger() {
        var plan = context.withExecutionMode(com.easyshell.server.ai.context.ChatExecutionMode.PLAN);
        assertEquals(Set.of("getTaskDetail", "getTaskStatus", "getTaskOutput"), Arrays.stream(factory.callbacks(plan))
                .map(c -> c.getToolDefinition().name()).collect(java.util.stream.Collectors.toSet()));
        verifyNoInteractions(tasks, calls, snapshots);
        assertEquals(com.easyshell.server.ai.context.ChatExecutionMode.PLAN,
                plan.withExecutionMode(com.easyshell.server.ai.context.ChatExecutionMode.BUILD).executionMode());
    }

    @Test void directBoundMethodAndSpringCallbackCannotDispatchInPlanEvenWithServerInvocation() throws Exception {
        var plan = context.withExecutionMode(com.easyshell.server.ai.context.ChatExecutionMode.PLAN);
        var constructor = ScopedOperationToolFactory.Bound.class.getDeclaredConstructors()[0];
        constructor.setAccessible(true);
        var bound = (ScopedOperationToolFactory.Bound) constructor.newInstance(factory, plan);
        var callback = Arrays.stream(org.springframework.ai.support.ToolCallbacks.from(bound))
                .filter(tool -> tool.getToolDefinition().name().equals("executeScript")).findFirst().orElseThrow();
        assertThrows(RuntimeException.class, () -> invoke(callback, script()));
        assertThrows(BusinessException.class, () -> bound.executeScript("echo read", List.of("host"), "task", 60));
        verifyNoInteractions(tasks, calls, snapshots, revalidator);
    }

    @Test void planEmptySelectionCannotBecomeGlobalOrGainReadsOrDispatch() {
        var empty = new AiToolContext(7L, "ip", "session", new AiToolContext.Hosts(new HostSelection(List.of())),
                com.easyshell.server.ai.context.ChatExecutionMode.PLAN);
        assertEquals(0, factory.callbacks(empty).length);
        assertEquals(0, factory.callbacks(empty.withExecutionMode(com.easyshell.server.ai.context.ChatExecutionMode.BUILD)).length);
        verifyNoInteractions(tasks, calls, snapshots, revalidator);
    }

    @Test void crossClusterSelectionUsesSelectedGateAndFullProofsForSubsetRequest() {
        var other = new ResourceScope("ra-other", ResourceType.HOST, "other", 2, 7L, "ip",
                List.of(new ResourceScope.HostTarget("other", 2)));
        var selected = new AiToolContext(7L, "ip", "session", new AiToolContext.Hosts(new HostSelection(List.of(other, scope))));
        var proofs = ResourceScopes.parentProofs(selected.scope());
        var task = new Task(); task.setId("task");
        var selection = new DispatchSource.Selection(DispatchSource.chatSession("session", "ip"), proofs, null);
        when(tasks.createAndDispatchSelected(any(), eq(7L), eq(selection))).thenReturn(task);
        var callback = Arrays.stream(factory.callbacks(selected)).filter(c -> c.getToolDefinition().name().equals("executeScript")).findFirst().orElseThrow();
        assertTrue(invoke(callback, script()).contains("DISPATCHED"));
        verify(tasks).createAndDispatchSelected(any(), eq(7L), eq(selection));
        assertThrows(RuntimeException.class, () -> invoke(callback, script().replace("host", "outside")));
        when(revalidator.revalidateReadScopes(proofs)).thenReturn(List.of(scope));
        assertThrows(RuntimeException.class, () -> invoke(callback, script()));
        verify(tasks, times(1)).createAndDispatchSelected(any(), anyLong(), any());
        verify(tasks, never()).createAndDispatch(any(), anyLong());
    }

    @Test void explicitEmptySelectionExposesNoOperations() {
        var selected = new AiToolContext(7L, "ip", "session", new AiToolContext.Hosts(new HostSelection(List.of())));
        assertEquals(0, factory.callbacks(selected).length);
        verifyNoInteractions(tasks, calls, snapshots, revalidator);
    }

    @Test void selectedHostConfirmationUsesExistingGateAndFullFrozenProofs() {
        var selected = new AiToolContext(7L, "ip", "session", new AiToolContext.Hosts(new HostSelection(List.of(scope))));
        var selection = new DispatchSource.Selection(DispatchSource.chatSession("session", "ip"), List.of(scope), null);
        when(tasks.createAndDispatchSelected(any(), eq(7L), eq(selection)))
                .thenThrow(new BusinessException(449, "confirm"));
        var pending = new Task(); pending.setId("pending");
        when(tasks.submitForConfirmationSelected(any(), eq(7L), eq("ai_auto"), eq("ip"), eq(selection)))
                .thenReturn(pending);
        assertTrue(invoke(tool(selected, "executeScript"), script()).contains("WAITING_CONFIRMATION"));
        verify(tasks).submitForConfirmationSelected(any(), eq(7L), eq("ai_auto"), eq("ip"), eq(selection));
    }

    @Test void incidentIdentityIsPreservedThroughTheRiskGateAndBoundToInvocationReplay() {
        var selected = new AiToolContext(7L, "ip", "session", new AiToolContext.Hosts(new HostSelection(List.of(scope))));
        var proof = new DispatchProvenance.Incident(4, 2, 6, "first");
        var origin = new OpsStartOrigin(OpsStartOrigin.Kind.INCIDENT, null, null);
        var links = new ChatSessionLinks(new ChatSessionLinks.Operations(4, 2L, 7, 6L, "first", origin), null, false);
        var expected = new DispatchSource.Selection(DispatchSource.chatSession("session", "ip"), List.of(scope), proof);
        var pending = new Task(); pending.setId("pending");
        when(tasks.createAndDispatchSelected(any(), eq(7L), eq(expected))).thenThrow(new BusinessException(449, "confirm"));
        when(tasks.submitForConfirmationSelected(any(), eq(7L), eq("ai_auto"), eq("ip"), eq(expected))).thenReturn(pending);
        assertTrue(invoke(tool(selected.withLinks(links), "executeScript"), script()).contains("WAITING_CONFIRMATION"));
        var ordinary = new DispatchSource.Selection(expected.source(), expected.proofs(), null);
        when(tasks.createAndDispatchSelected(any(), eq(7L), eq(ordinary))).thenReturn(pending);
        assertTrue(invoke(tool(selected, "executeScript"), script()).contains("DISPATCHED"));
        var digests = ArgumentCaptor.forClass(String.class);
        verify(calls, times(2)).execute(eq("server-call"), digests.capture(), any(), any());
        assertNotEquals(digests.getAllValues().get(0), digests.getAllValues().get(1));
    }

    @Test void incidentFollowUpCanReadAutomatedTasksAcrossRequestOriginsAndAfterApproval() {
        var saved = new ResourceScope("resource", ResourceType.HOST, "host", 5L, 7L, "ai-ops", scope.hosts());
        var incident = new DispatchProvenance.Incident(4, 2, 6, "first");
        var task = readableTask("session").getTask();
        task.setCreatedBy(7L);
        task.setFinishedAt(java.time.LocalDateTime.now());
        task.setProvenanceJson(new DispatchProvenanceCodec().encode(new DispatchProvenance(3,
                DispatchProvenance.Mode.HOST_SELECTION, 7L, DispatchSource.chatSession("session", saved.sourceIp()),
                "session", null, null, null, null, 0, 0, null, List.of(saved), incident)));
        var followUp = incidentReader(scope, "first");
        for (String name : List.of("getTaskDetail", "getTaskOutput", "getTaskStatus")) {
            String result = invoke(tool(followUp, name), "{\"taskId\":\"task\"}");
            assertTrue(result.contains("\"status\":2"));
            assertFalse(result.contains("synthetic-password"));
        }
        assertTrue(factory.completedResult(followUp, "task").contains("\"status\":2"));
        verifyNoInteractions(tasks, calls);

        var replaced = new ResourceScope("different-resource", ResourceType.HOST, "host", 5L, 7L, "ip", scope.hosts());
        for (var reader : List.of(incidentReader(replaced, "first"), incidentReader(scope, "another-run"),
                followUp.withLinks(ChatSessionLinks.NONE))) {
            var denied = ServerToolInvocation.capture("read", reader, "getTaskDetail",
                    () -> tool(reader, "getTaskDetail").call("{\"taskId\":\"task\"}"));
            assertEquals("TASK_READ_FORBIDDEN", denied.outcome().code());
        }
    }

    private AiToolContext incidentReader(ResourceScope current, String firstRun) {
        var origin = new OpsStartOrigin(OpsStartOrigin.Kind.INCIDENT, null, null);
        var start = new ChatSessionLinks.Operations(4, 2L, 7, 6L, firstRun, origin);
        return new AiToolContext(7L, current.sourceIp(), "session", new AiToolContext.Hosts(new HostSelection(List.of(current))))
                .withLinks(new ChatSessionLinks(start, null, false));
    }

    @Test void scopeChangeIsIdentifiedByTheDispatchCodeOnly() {
        when(tasks.createAndDispatch(any(), eq(7L), any(), eq(scope)))
                .thenThrow(new BusinessException(409, DispatchProvenanceService.SCOPE_CHANGED, "Changed"))
                .thenThrow(new BusinessException(409, "Dispatch source or resource scope changed or unavailable"));
        var callback = tool("executeScript");
        assertTrue(invoke(callback, script()).contains("SCOPE_CHANGED"));
        assertThrows(RuntimeException.class, () -> invoke(callback, script()));
        verify(tasks, never()).submitForConfirmation(any(), any(), any(), any(), any(), any());
    }

    @Test void investigationReceiptUsesExecutingRunAndExistingTask() {
        var evidence = mock(HostSecurityDispatchEvidence.class);
        factory.setInvestigationEvidence(evidence);
        var binding = new HostSecurityDispatchEvidence.RunBinding(12L, "run-actual", "session", 7L);
        when(evidence.boundRun("run-actual", "session", 7L)).thenReturn(binding);
        var task = new Task(); task.setId("fixture-task");
        when(tasks.createAndDispatch(any(TaskCreateRequest.class), eq(7L), any(DispatchSource.class), eq(scope)))
                .thenReturn(task);

        String result = new OrchestrationRun("run-actual").call(() -> ServerToolInvocation.call("fixture-invocation",
                () -> tool("executeScript").call(script())));

        assertTrue(result.contains("fixture-task"));
        var ordered = inOrder(evidence, tasks);
        ordered.verify(evidence).boundRun("run-actual", "session", 7L);
        ordered.verify(tasks).createAndDispatch(any(TaskCreateRequest.class), eq(7L), any(DispatchSource.class), eq(scope));
        ordered.verify(evidence).append(binding, "fixture-invocation", "fixture-task", false);
    }

    @Test void hostSelectionResultsRequireExactProofSetAndSessionAndMaskOutput() {
        var detail = readableTask("session");
        var selected = new AiToolContext(7L, "ip", "session", new AiToolContext.Hosts(new HostSelection(List.of(scope))));
        detail.getTask().setProvenanceJson(new DispatchProvenanceCodec().encode(new DispatchProvenance(2,
                DispatchProvenance.Mode.HOST_SELECTION, 7L, DispatchSource.chatSession("session", "ip"), "session",
                null, null, null, null, 0, 0, null, List.of(scope))));
        assertFalse(invoke(tool(selected, "getTaskOutput"), "{\"taskId\":\"task\"}").contains("synthetic-password"));
        var other = new ResourceScope("ra-other", ResourceType.HOST, "other", 2, 7L, "ip",
                List.of(new ResourceScope.HostTarget("other", 2)));
        detail.getTask().setProvenanceJson(new DispatchProvenanceCodec().encode(new DispatchProvenance(2,
                DispatchProvenance.Mode.HOST_SELECTION, 7L, DispatchSource.chatSession("session", "ip"), "session",
                null, null, null, null, 0, 0, null, List.of(scope, other))));
        assertThrows(RuntimeException.class, () -> invoke(tool(selected, "getTaskOutput"), "{\"taskId\":\"task\"}"));
    }

    @Test void requiresServerInvocationAndRejectsModelIdentityOrConfirmationFields() {
        var callback = tool("executeScript");
        assertThrows(RuntimeException.class, () -> callback.call(script()));
        for (String extra : List.of("userId", "scope", "sourceIp", "toolCallId", "approvalStatus", "authority")) {
            assertThrows(RuntimeException.class, () -> invoke(callback, script().replace("}", ",\"" + extra + "\":\"override\"}")));
        }
        verifyNoInteractions(tasks, calls);
    }

    @Test void outsideHostAndChangedScopeNeverDispatch() {
        var callback = tool("executeScript");
        assertThrows(RuntimeException.class, () -> invoke(callback, script().replace("host", "outside")));
        when(revalidator.revalidateReadScopes(List.of(scope))).thenReturn(List.of(new ResourceScope("resource", ResourceType.HOST,
                "host", 6L, 7L, "ip", List.of(new ResourceScope.HostTarget("host", 6L)))));
        assertThrows(RuntimeException.class, () -> invoke(callback, script()));
        verifyNoInteractions(tasks, calls);
    }

    @Test void clusterMembershipRevisionChangeRejectsPreviouslyCreatedCallback() {
        var cluster = new ResourceScope("resource", ResourceType.CLUSTER, "12", 0,
                7L, "ip", List.of(new ResourceScope.HostTarget("host", 5L)), 2L);
        var actor = new AiToolContext(7L, "ip", "session", new AiToolContext.Resource(cluster));
        var callback = Arrays.stream(factory.callbacks(actor)).filter(c -> c.getToolDefinition().name().equals("executeScript")).findFirst().orElseThrow();
        when(revalidator.revalidateReadScopes(List.of(cluster))).thenReturn(List.of(new ResourceScope("resource", ResourceType.CLUSTER,
                "12", 0, 7L, "ip", cluster.hosts(), 3L)));
        assertThrows(RuntimeException.class, () -> invoke(callback, script()));
        verifyNoInteractions(tasks, calls);
    }

    @Test void malformedDuplicateAndTrailingArgumentsAreRejected() {
        var callback = tool("executeScript");
        for (String args : List.of(script() + " {}", script().replace("\"echo ok\"", "12"),
                script().replace("\"echo ok\"", "\"echo ok\",\"scriptContent\":\"other\""))) {
            assertThrows(RuntimeException.class, () -> invoke(callback, args));
        }
        verifyNoInteractions(tasks, calls);
    }

    @Test void dispatchUsesScopedTaskGateAndTrustedCallIdentity() {
        var task = new Task(); task.setId("task");
        when(tasks.createAndDispatch(any(), eq(7L), any(DispatchSource.class), eq(scope))).thenReturn(task);
        assertTrue(invoke(tool("executeScript"), script()).contains("DISPATCHED"));
        var request = ArgumentCaptor.forClass(TaskCreateRequest.class);
        verify(tasks).createAndDispatch(request.capture(), eq(7L), eq(DispatchSource.chatSession("session", "ip")), eq(scope));
        assertEquals(List.of("host"), request.getValue().getAgentIds());
        assertEquals("echo ok", request.getValue().getScriptContent());
        verify(calls).execute(eq("server-call"), matches("[0-9a-f]{64}"), any(), any());
        verify(tasks, never()).createAndDispatch(any(), anyLong());
    }

    @Test void gate449CreatesPlatformConfirmationWithoutModelApproval() {
        when(tasks.createAndDispatch(any(), eq(7L), any(DispatchSource.class), eq(scope)))
                .thenThrow(new BusinessException(449, "confirmation required"));
        var pending = new Task(); pending.setId("pending");
        when(tasks.submitForConfirmation(any(), eq(7L), eq("ai_auto"), eq("ip"), any(), eq(scope))).thenReturn(pending);
        String result = invoke(tool("executeScript"), script());
        assertTrue(result.contains("WAITING_CONFIRMATION"));
        assertTrue(result.contains("pending"));
        verify(tasks, never()).confirmExecution(anyString(), anyLong());
    }

    @Test void taskGenerationMismatchIsDeniedBeforeTaskDetail() {
        when(snapshots.findComplete("task")).thenReturn(Optional.of(new TaskTargetSnapshot("task",
                List.of(new TaskTargetSnapshot.Target("host", 6L)))));
        assertThrows(RuntimeException.class, () -> invoke(tool("getTaskOutput"), "{\"taskId\":\"task\"}"));
        var denied = ServerToolInvocation.capture("read", context, "getTaskDetail",
                () -> tool("getTaskDetail").call("{\"taskId\":\"task\"}"));
        assertNotNull(denied.failure());
        assertEquals("TASK_READ_FORBIDDEN", denied.outcome().code());
        verifyNoInteractions(reads);
    }

    @Test void matchingHostCannotBypassTaskVisibility() {
        when(snapshots.findComplete("task")).thenReturn(Optional.of(new TaskTargetSnapshot("task",
                List.of(new TaskTargetSnapshot.Target("host", 5L)))));
        when(reads.detail(7L, "task")).thenReturn(Optional.empty());
        for (String name : List.of("getTaskDetail", "getTaskStatus", "getTaskOutput")) {
            assertThrows(RuntimeException.class, () -> invoke(tool(name), "{\"taskId\":\"task\"}"));
        }
        verify(reads, times(3)).detail(7L, "task");
    }

    @Test void matchingTaskStatusAndOutputArePurposeBuiltAndMasked() {
        readableTask("session");
        String result = invoke(tool("getTaskOutput"), "{\"taskId\":\"task\"}");
        assertEquals(result, invoke(tool("getTaskDetail"), "{\"taskId\":\"task\"}"));
        assertTrue(result.contains("host"));
        assertFalse(result.contains("synthetic-password"));
        assertFalse(result.contains("scriptContent"));
        assertFalse(invoke(tool("getTaskStatus"), "{\"taskId\":\"task\"}").contains("output"));
    }

    @Test void onlyDetailWaitsAndRevalidatesBeforeReleasingOutput() {
        var running = readableTask("session");
        running.getTask().setStatus(1);
        var done = readableTask("session");
        done.getJobs().get(0).setOutput("completed-output");
        when(reads.detail(7L, "task")).thenReturn(Optional.of(running), Optional.of(running), Optional.of(done));
        assertFalse(invoke(tool("getTaskOutput"), "{\"taskId\":\"task\"}").contains("completed-output"));
        verify(reads, never()).running(anyLong(), anyString());
        assertTrue(invoke(tool("getTaskDetail"), "{\"taskId\":\"task\"}").contains("completed-output"));
        verify(reads).running(7L, "task");
        verify(snapshots, times(3)).findComplete("task");
    }

    @Test void changedGenerationDuringWaitCannotReleaseOutput() {
        var running = readableTask("session");
        running.getTask().setStatus(1);
        when(reads.running(7L, "task")).thenAnswer(call -> {
            when(snapshots.findComplete("task")).thenReturn(Optional.empty());
            return false;
        });
        assertThrows(RuntimeException.class, () -> invoke(tool("getTaskDetail"), "{\"taskId\":\"task\"}"));
        verify(reads).running(7L, "task");
        verify(reads).detail(7L, "task");
    }

    @Test void resumedReadRequiresCurrentAccessAndNeverFallsBackToSavedOutput() {
        var detail = readableTask("session");
        detail.getTask().setCreatedBy(7L);
        assertNull(factory.completedResult(context, "task"));
        detail.getTask().setFinishedAt(java.time.LocalDateTime.now());
        assertFalse(factory.completedResult(context, "task").contains("synthetic-password"));
        when(revalidator.revalidateReadScopes(any())).thenReturn(List.of());
        assertThrows(BusinessException.class, () -> factory.completedResult(context, "task"));
        verify(reads, times(2)).detail(7L, "task");
    }

    @Test void otherSessionTaskOnSameHostIsRejected() {
        readableTask("other-session");
        assertThrows(RuntimeException.class, () -> invoke(tool("getTaskStatus"), "{\"taskId\":\"task\"}"));
    }

    @Test void selectedDispatchPassesCompleteParentProofAndOnlySelectedTargets() {
        var parent = clusterProof();
        var selected = selected(parent, List.of("host"));
        var task = new Task(); task.setId("task");
        when(tasks.createAndDispatch(any(), eq(7L), any(DispatchSource.class), eq(parent))).thenReturn(task);
        assertTrue(invoke(tool(selected, "executeScript"), script()).contains("DISPATCHED"));
        var request = ArgumentCaptor.forClass(TaskCreateRequest.class);
        verify(tasks).createAndDispatch(request.capture(), eq(7L), any(DispatchSource.class), eq(parent));
        assertEquals(List.of("host"), request.getValue().getAgentIds());
        assertEquals(2, parent.hosts().size());
        verify(revalidator, atLeastOnce()).revalidateReadScopes(List.of(parent));
    }

    @Test void modelCannotExpandSelectedTargetsToOtherParentMembers() {
        var callback = tool(selected(clusterProof(), List.of("host")), "executeScript");
        assertThrows(RuntimeException.class, () -> invoke(callback, script().replace("host", "other")));
        verifyNoInteractions(tasks, calls);
    }

    @Test void selectionIsBoundIntoIntentEvenWhenRequestedTargetsAreIdentical() {
        var parent = clusterProof();
        var task = new Task(); task.setId("task");
        when(tasks.createAndDispatch(any(), eq(7L), any(DispatchSource.class), eq(parent))).thenReturn(task);
        invoke(tool(selected(parent, List.of("host")), "executeScript"), script());
        invoke(tool(selected(parent, List.of("host", "other")), "executeScript"), script());
        var digests = ArgumentCaptor.forClass(String.class);
        verify(calls, times(2)).execute(eq("server-call"), digests.capture(), any(), any());
        assertNotEquals(digests.getAllValues().get(0), digests.getAllValues().get(1));
    }

    @Test void emptySelectionCannotDispatchAndParentChangesOutsideSelectionStillInvalidate() {
        var parent = clusterProof();
        assertEquals(0, factory.callbacks(selected(parent, List.of())).length);
        var callback = tool(selected(parent, List.of("host")), "executeScript");
        when(revalidator.revalidateReadScopes(List.of(parent))).thenReturn(List.of(new ResourceScope("resource", ResourceType.CLUSTER,
                "12", 0, 7L, "ip", List.of(new ResourceScope.HostTarget("host", 5L),
                new ResourceScope.HostTarget("other", 9L)), 2L)));
        assertThrows(RuntimeException.class, () -> invoke(callback, script()));
        verifyNoInteractions(tasks, calls);
    }

    @Test void selectedConfirmationRetainsCompleteParentProof() {
        var parent = clusterProof();
        when(tasks.createAndDispatch(any(), eq(7L), any(DispatchSource.class), eq(parent)))
                .thenThrow(new BusinessException(449, "confirm"));
        var pending = new Task(); pending.setId("pending");
        when(tasks.submitForConfirmation(any(), eq(7L), eq("ai_auto"), eq("ip"), any(), eq(parent))).thenReturn(pending);
        assertTrue(invoke(tool(selected(parent, List.of("host")), "executeScript"), script()).contains("WAITING_CONFIRMATION"));
        var request = ArgumentCaptor.forClass(TaskCreateRequest.class);
        verify(tasks).submitForConfirmation(request.capture(), eq(7L), eq("ai_auto"), eq("ip"), any(), eq(parent));
        assertEquals(List.of("host"), request.getValue().getAgentIds());
    }

    @Test void selectedReadRejectsTasksContainingUnselectedParentMemberBeforeDetails() {
        when(snapshots.findComplete("task")).thenReturn(Optional.of(new TaskTargetSnapshot("task",
                List.of(new TaskTargetSnapshot.Target("host", 5L), new TaskTargetSnapshot.Target("other", 8L)))));
        var actor = selected(clusterProof(), List.of("host"));
        for (String name : List.of("getTaskDetail", "getTaskStatus", "getTaskOutput")) {
            assertThrows(RuntimeException.class, () -> invoke(tool(actor, name), "{\"taskId\":\"task\"}"));
        }
        verifyNoInteractions(tasks, reads);
    }

    @Test void selectedReadAllowsSelectedTaskWithUntrimmedSavedProof() {
        var parent = clusterProof();
        var detail = readableTask("session");
        detail.getTask().setProvenanceJson(new DispatchProvenanceCodec().encode(new DispatchProvenance(1,
                DispatchProvenance.Mode.RESOURCE, 7L, DispatchSource.chatSession("session", "ip"), "session",
                null, null, null, null, 0, 0, parent)));
        String result = invoke(tool(selected(parent, List.of("host")), "getTaskOutput"), "{\"taskId\":\"task\"}");
        assertTrue(result.contains("host"));
        assertFalse(result.contains("other"));
        assertFalse(result.contains("synthetic-password"));
    }

    private ResourceScope clusterProof() {
        return new ResourceScope("resource", ResourceType.CLUSTER, "12", 0, 7L, "ip",
                List.of(new ResourceScope.HostTarget("host", 5L), new ResourceScope.HostTarget("other", 8L)), 2L);
    }

    private AiToolContext selected(ResourceScope parent, List<String> hosts) {
        return new AiToolContext(7L, "ip", "session", new AiToolContext.Selected(ResourceSelection.select(parent, hosts)));
    }

    private TaskDetailVO readableTask(String session) {
        when(snapshots.findComplete("task")).thenReturn(Optional.of(new TaskTargetSnapshot("task",
                List.of(new TaskTargetSnapshot.Target("host", 5L)))));
        var task = new Task(); task.setId("task"); task.setStatus(2);
        task.setProvenanceJson(new DispatchProvenanceCodec().encode(new DispatchProvenance(1,
                DispatchProvenance.Mode.RESOURCE, 7L, DispatchSource.chatSession(session, "ip"), session,
                null, null, null, null, 0, 0, scope)));
        var job = new Job(); job.setTaskId("task"); job.setAgentId("host"); job.setTargetGeneration(5L);
        job.setOutput("password=synthetic-password");
        var detail = new TaskDetailVO(task, List.of(job), null);
        when(reads.detail(7L, "task")).thenReturn(Optional.of(detail));
        return detail;
    }

    private ToolCallback tool(String name) {
        return tool(context, name);
    }
    private ToolCallback tool(AiToolContext actor, String name) {
        return Arrays.stream(factory.callbacks(actor)).filter(c -> c.getToolDefinition().name().equals(name)).findFirst().orElseThrow();
    }
    private static String invoke(ToolCallback callback, String args) {
        return ServerToolInvocation.call("server-call", () -> callback.call(args));
    }
    private static String script() { return "{\"scriptContent\":\"echo ok\",\"agentIds\":[\"host\"]}"; }
}
