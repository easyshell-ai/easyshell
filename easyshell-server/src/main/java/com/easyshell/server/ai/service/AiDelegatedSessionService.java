package com.easyshell.server.ai.service;

import com.easyshell.server.ai.agent.AgentDefinition;
import com.easyshell.server.ai.orchestrator.AgentEvent;
import com.easyshell.server.ai.orchestrator.OrchestrationRun;
import com.easyshell.server.ai.orchestrator.OrchestratorEngine;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.BeanUtils;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.scheduler.Schedulers;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;

/** Shared admission/execution for synchronous and background delegation. No dispatch authority. */
@Service
public class AiDelegatedSessionService {
    private static final Logger log = LoggerFactory.getLogger(AiDelegatedSessionService.class);
    private final AiDelegatedSessionWriter writer;
    private final AiChatRuns runs;
    private final OrchestratorEngine engine;
    private final ChatModelFactory models;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.easyshell.server.ai.context.SessionMutationLease sessionMutationLease;
    private com.easyshell.server.ai.repository.AiChatSessionRepository sessions;
    private com.easyshell.server.security.LiteUserAccess users;
    private SubagentTerminalNotificationService terminalNotifications;
    private ChatTurnService chatTurns;

    @org.springframework.beans.factory.annotation.Autowired
    public void setResultAccess(com.easyshell.server.ai.repository.AiChatSessionRepository sessions,
                                com.easyshell.server.security.LiteUserAccess users) {
        this.sessions = sessions;
        this.users = users;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setTerminalNotifications(SubagentTerminalNotificationService terminalNotifications) {
        this.terminalNotifications = terminalNotifications;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setChatTurns(ChatTurnService chatTurns) {
        this.chatTurns = chatTurns;
    }

    public AiDelegatedSessionService(AiDelegatedSessionWriter writer, AiChatRuns runs,
                                    @Lazy OrchestratorEngine engine, ChatModelFactory models) {
        this.writer = writer;
        this.runs = runs;
        this.engine = engine;
        this.models = models;
    }

    public record Result(String childSessionId, String runId, String status, String content) { }

    /** Historical read only: never revalidate current host generations or admit execution. */
    @org.springframework.transaction.annotation.Transactional(readOnly = true)
    public Result result(AiToolContext parent, String runId) {
        if (parent == null || runId == null || runId.isBlank() || sessions == null || users == null) {
            throw new IllegalStateException("Trusted parent context and result access required");
        }
        users.requireActive(parent.userId());
        var source = sessions.findById(parent.sessionId()).orElseThrow(() ->
                new com.easyshell.server.common.exception.BusinessException(404, "Parent session not found"));
        String childId = runs.sessionId(runId);
        var child = sessions.findById(childId).orElseThrow(() ->
                new com.easyshell.server.common.exception.BusinessException(404, "Child session not found"));
        // Lite users share business access; this is invocation lineage, not a creator ACL.
        if (childId.equals(source.getId()) || !source.getId().equals(child.getParentSessionId())) {
            throw new com.easyshell.server.common.exception.BusinessException(403, "Direct child run required");
        }
        var snapshot = runs.snapshot(runId);
        if (!childId.equals(snapshot.sessionId())) {
            throw new IllegalStateException("Delegated run session changed");
        }
        return new Result(childId, snapshot.runId(), snapshot.status(), snapshot.content());
    }

    public Result delegate(AiToolContext parent, AgentDefinition definition, String description,
                           String prompt, boolean async) {
        return delegate(parent, definition, description, prompt, async, async);
    }

    public Result delegate(AiToolContext parent, AgentDefinition definition, String description,
                           String prompt, boolean async, boolean allowChildSuspension) {
        return delegate(parent, definition, description, prompt, async, allowChildSuspension, false);
    }

    public Result delegate(AiToolContext parent, AgentDefinition definition, String description,
                           String prompt, boolean async, boolean allowChildSuspension, boolean parentLinkRequired) {
        if (parentLinkRequired && (async || !allowChildSuspension)) {
            throw new IllegalArgumentException("Parent link requires a suspending synchronous delegate");
        }
        var frozen = new AgentDefinition();
        BeanUtils.copyProperties(definition, frozen);
        var child = writer.create(parent, frozen, description, prompt);
        var lifetime = new OrchestrationRun(null, parentLinkRequired);
        var finalized = new CompletableFuture<Void>();
        var registered = new AtomicReference<String>();
        OrchestrationRun parentRun = OrchestrationRun.current();
        var cancellation = new AtomicReference<AutoCloseable>();
        var eventSink = new AtomicReference<reactor.core.publisher.FluxSink<AgentEvent>>();
        // No total task deadline: provider requests and tool executions own their technical timeouts.
        Flux<AgentEvent> source = Flux.create(sink -> {
            eventSink.set(sink);
            sink.onCancel(lifetime::cancel);
            lifetime.start(work -> Schedulers.boundedElastic().schedule(work), () -> {
                lifetime.stage("require_execution");
                try {
                    writer.requireExecution(child);
                    lifetime.stage("execute_subagent");
                    String text = allowChildSuspension
                            ? engine.executeAsSubAgent(frozen, prompt, models, child, sink::next, true)
                            : engine.executeAsSubAgent(frozen, prompt, models, child, sink::next);
                    lifetime.stage("complete_stream");
                    if (!lifetime.isWaitingInput()) lifetime.finishDelegatedResponse(text);
                    sink.next(AgentEvent.done(child.sessionId()));
                    sink.complete();
                } catch (Exception error) {
                    lifetime.fail();
                    String stage = lifetime.stage() == null ? "unknown" : lifetime.stage();
                    log.warn("AI_DELEGATED_EXECUTION_FAILED runId={} stage={} exception={}",
                            registered.get(), stage, error.getClass().getName());
                    sink.next(AgentEvent.error("Delegated execution failed"));
                    sink.complete();
                }
            });
        });
        AiChatRuns.Snapshot started;
        try {
            if (sessionMutationLease != null) {
                sessionMutationLease.reserveUntilFinalized(child.sessionId(), finalized);
            }
            started = runs.start(child.sessionId(), source, finalized, () -> lifetime, runId -> {
                registered.set(runId);
                lifetime.bindRunId(runId);
                lifetime.bindSession(child.sessionId(), null);
                if (chatTurns != null) {
                    chatTurns.onRunStarted(child.sessionId(), parent.userId(), runId, null, null, true);
                }
                // Install before source admission. A queued stop must persist the child terminal message too.
                lifetime.quiescence().whenComplete((ignored, failure) -> {
                    String notificationId = null;
                    try {
                        String status = lifetime.isFailed() ? "failed" : lifetime.isCancelled() ? "cancelled" : "success";
                        var segments = lifetime.snapshotSegment().segments();
                        Long messageId = segments.stream().anyMatch(segment -> ShellInvocationService.isShellTool(segment.getToolName()))
                                ? writer.complete(child, lifetime.response(), status, segments)
                                : writer.complete(child, lifetime.response(), status);
                        runs.bindAssistantMessage(runId, messageId);
                        if (chatTurns != null) chatTurns.bindAssistantMessage(runId, messageId);
                        if (async && !lifetime.isWaitingInput() && terminalNotifications != null) {
                            String terminalStatus = lifetime.isFailed() ? "FAILED"
                                    : lifetime.isCancelled() ? "CANCELLED" : "COMPLETED";
                            try {
                                notificationId = terminalNotifications.record(
                                        parent.sessionId(), child.sessionId(), runId,
                                        parent.userId(), parent.sourceIp(),
                                        frozen.getName(), description, terminalStatus, lifetime.response());
                            } catch (RuntimeException notifyFailure) {
                                log.warn("AI_DELEGATED_NOTIFY_RECORD_FAILED runId={} exception={}",
                                        runId, notifyFailure.getClass().getName());
                            }
                        }
                        finalized.complete(null);
                    } catch (Exception error) {
                        lifetime.fail();
                        log.warn("AI_DELEGATED_FINALIZE_FAILED runId={} stage=terminal_persist exception={}",
                                runId, error.getClass().getName());
                        finalized.completeExceptionally(error);
                    } finally {
                        var sink = eventSink.get();
                        if (sink != null && !sink.isCancelled()) sink.complete();
                    }
                    if (notificationId != null && terminalNotifications != null) {
                        final String deliverId = notificationId;
                        Schedulers.boundedElastic().schedule(() -> {
                            try {
                                terminalNotifications.deliverPending(deliverId);
                            } catch (RuntimeException deliverFailure) {
                                log.warn("AI_DELEGATED_NOTIFY_DELIVER_FAILED notificationId={} exception={}",
                                        deliverId, deliverFailure.getClass().getName());
                            }
                        });
                    }
                });
                lifetime.onCancel(lifetime::finishScheduling);
                cancellation.set(parentRun == null ? () -> {} : parentRun.onCancel(lifetime::cancel));
            });
        } catch (RuntimeException error) {
            lifetime.fail();
            lifetime.cancel();
            // If recovery admission itself failed, no registry callback owns terminal persistence.
            if (registered.get() == null) {
                try { writer.complete(child, "", "failed"); }
                catch (RuntimeException terminalError) { error.addSuppressed(terminalError); }
                finally { finalized.completeExceptionally(error); }
            }
            try { closeCancellation(cancellation.get()); }
            catch (RuntimeException closeError) { error.addSuppressed(closeError); }
            throw error;
        }
        finalized.whenComplete((ignored, error) -> {
            closeCancellation(cancellation.get());
        });
        if (!async) finalized.join();
        var snapshot = async ? started : runs.snapshot(started.runId());
        // The registry records the terminal status when finalized completes. Read
        // that status for sync runs too: disposing the completed source may invoke
        // the Flux onCancel hook afterwards and must not turn COMPLETED into
        // CANCELLED. The async path already uses the same snapshot.
        String status = snapshot.status();
        return new Result(child.sessionId(), snapshot.runId(), status, snapshot.content());
    }

    private static void closeCancellation(AutoCloseable cancellation) {
        if (cancellation == null) return;
        try { cancellation.close(); }
        catch (Exception error) { throw new IllegalStateException("Cannot detach parent cancellation", error); }
    }
}
