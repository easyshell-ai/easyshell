package com.easyshell.server.ai.service;

import com.easyshell.server.ai.agent.AgentDefinition;
import com.easyshell.server.ai.capability.TurnToolContext;
import com.easyshell.server.ai.context.SessionMutationLease;
import com.easyshell.server.ai.orchestrator.AgentEvent;
import com.easyshell.server.ai.orchestrator.OrchestrationRun;
import com.easyshell.server.ai.orchestrator.OrchestratorEngine;
import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.security.LiteUserAccess;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.BeanUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import reactor.core.publisher.Flux;

import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/** Admits a durable child run and returns without waiting for its execution or terminal write. */
@Service
public class AiDelegatedSessionService {
    private static final Logger log = LoggerFactory.getLogger(AiDelegatedSessionService.class);
    private final AiDelegatedSessionWriter writer;
    private final AiChatRuns runs;
    private final OrchestratorEngine engine;
    private final ExecutorService workers = OrchestrationRun.blockingWorkers("chat-delegate");

    @PreDestroy
    void shutdownWorkers() { workers.shutdown(); }

    private SessionMutationLease sessionMutationLease;
    private AiChatSessionRepository sessions;
    private LiteUserAccess users;
    private SubagentTerminalNotificationService terminalNotifications;
    private ChatTurnService chatTurns;
    private JdbcTemplate jdbc;

    @Autowired
    public void setResultAccess(AiChatSessionRepository sessions, LiteUserAccess users) {
        this.sessions = sessions;
        this.users = users;
    }

    @Autowired
    void setExecutionServices(ChatTurnService chatTurns, SubagentTerminalNotificationService terminalNotifications,
                              SessionMutationLease sessionMutationLease, JdbcTemplate jdbc) {
        this.chatTurns = chatTurns;
        this.terminalNotifications = terminalNotifications;
        this.sessionMutationLease = sessionMutationLease;
        this.jdbc = jdbc;
    }

    public AiDelegatedSessionService(AiDelegatedSessionWriter writer, AiChatRuns runs,
                                    @Lazy OrchestratorEngine engine) {
        this.writer = writer;
        this.runs = runs;
        this.engine = engine;
    }

    public record Result(String childSessionId, String runId, String status, String content) { }

    private record Task(long messageId, String text) { }

    /** Verify the admission after commit, before exposing a message identity to the model loop. */
    private void bindInput(OrchestrationRun run, AiToolContext child, String parentId, Task task) {
        boolean matches = jdbc.query("""
                SELECT i.run_id,i.session_id,i.input_kind,i.delivery,i.source_ref,
                       m.session_id AS message_session,m.role,m.content,s.parent_session_id
                FROM ai_chat_input i
                JOIN ai_chat_message m ON m.id=i.message_id AND m.session_id=i.session_id
                JOIN ai_chat_session s ON s.id=i.session_id
                WHERE i.message_id=? AND i.run_id=? AND i.session_id=? AND i.execution_user_id=? AND i.requested_by IS NULL
                  AND m.tool_call_id IS NULL
                  AND NOT EXISTS (SELECT 1 FROM ai_chat_input x WHERE x.run_id=i.run_id AND x.id<>i.id)
                """, rs -> rs.next() && run.runId().equals(rs.getString("run_id"))
                && child.sessionId().equals(rs.getString("session_id"))
                && ChatInputs.Kind.DELEGATION.name().equals(rs.getString("input_kind"))
                && "DIRECT".equals(rs.getString("delivery"))
                && parentId.equals(rs.getString("source_ref")) && parentId.equals(rs.getString("parent_session_id"))
                && child.sessionId().equals(rs.getString("message_session")) && "user".equals(rs.getString("role"))
                && task.text().equals(rs.getString("content")), task.messageId(), run.runId(), child.sessionId(), child.userId());
        if (!matches) throw new IllegalStateException("Delegated input unavailable");
        run.bindDelegatedInput(task.messageId());
    }

    /** Historical read only: never revalidate current host generations or admit execution. */
    @Transactional(readOnly = true)
    public Result result(AiToolContext parent, String runId) {
        if (parent == null || runId == null || runId.isBlank() || sessions == null || users == null) {
            throw new IllegalStateException("Trusted parent context and result access required");
        }
        users.requireActive(parent.userId());
        var source = sessions.findById(parent.sessionId()).orElseThrow(() ->
                new BusinessException(404, "Parent session not found"));
        String childId = runs.sessionId(runId);
        var child = sessions.findById(childId).orElseThrow(() ->
                new BusinessException(404, "Child session not found"));
        // Lite users share business access; this is invocation lineage, not a creator ACL.
        if (childId.equals(source.getId()) || !source.getId().equals(child.getParentSessionId())) {
            throw new BusinessException(403, "Direct child run required");
        }
        var snapshot = runs.snapshot(runId);
        if (!childId.equals(snapshot.sessionId())) {
            throw new IllegalStateException("Delegated run session changed");
        }
        return result(snapshot);
    }

    private static Result result(AiChatRuns.Snapshot snapshot) {
        // A stream error or partial answer is not yet an acknowledged child result.
        if (!snapshot.finalized()) {
            String status = switch (snapshot.status()) {
                case "STOPPING", "UNKNOWN" -> snapshot.status();
                default -> "RUNNING";
            };
            return new Result(snapshot.sessionId(), snapshot.runId(), status, "");
        }
        return new Result(snapshot.sessionId(), snapshot.runId(), snapshot.status(), snapshot.content());
    }

    public Result delegate(AiToolContext parent, AgentDefinition definition, String description, String prompt) {
        return delegate(parent, definition, description, prompt, null, List.of(), List.of());
    }

    /** Only pre-dispatch refusals have a known negative outcome. */
    public static final class Rejected extends BusinessException {
        private Rejected() { super(409, "Child session or tool selection unavailable"); }
        private Rejected(RuntimeException failure) { this(); initCause(failure); }
    }

    public Result delegate(AiToolContext parent, AgentDefinition definition, String description, String prompt,
                           String childSessionId, List<String> toolIds, List<String> groupIds) {
        boolean followUp = childSessionId != null;
        if (followUp && (childSessionId.isBlank() || childSessionId.equals(parent.sessionId())
                || !toolIds.isEmpty() || !groupIds.isEmpty())) throw new Rejected();
        var frozen = new AgentDefinition();
        BeanUtils.copyProperties(definition, frozen);
        var child = followUp ? new AiToolContext(parent.userId(), parent.sourceIp(), childSessionId,
                parent.scope(), parent.executionMode()) : writer.newChild(parent);
        var admitted = new AtomicReference<Task>();
        var lifetime = new OrchestrationRun(null, true);
        var finalized = new CompletableFuture<Void>();
        var released = new CompletableFuture<Void>();
        OrchestrationRun parentRun = OrchestrationRun.current();
        Flux<AgentEvent> source = lifetime.events(workers, sink -> {
            lifetime.stage("require_execution");
            try {
                writer.requireExecution(child);
                if (lifetime.isCancelled()) return;
                var task = admitted.get();
                bindInput(lifetime, child, parent.sessionId(), task);
                if (lifetime.isCancelled()) return;
                lifetime.stage("execute_subagent");
                if (followUp) engine.executeAsSubAgent(frozen, task.text(), lifetime, child, sink,
                        writer.history(child, task.messageId()));
                else engine.executeAsSubAgent(frozen, task.text(), lifetime, child, sink);
            } catch (Exception error) {
                if (lifetime.isCancelled()) return;
                lifetime.fail();
                log.warn("AI_DELEGATED_EXECUTION_FAILED runId={} stage={} exception={}",
                        lifetime.runId(), lifetime.stage(), error.getClass().getName());
                sink.next(AgentEvent.failure(AgentEvent.Failure.CHAT_RUN_FAILED));
            }
        });
        try {
            try {
                sessionMutationLease.reserveUntilFinalized(child.sessionId(), released);
            } catch (BusinessException busy) {
                throw new Rejected();
            }
            var turn = new AtomicReference<ChatTurnService.Turn>();
            Consumer<String> registered = runId -> {
                // Keep the lease through retries until the message, snapshot and outbox commit together.
                runs.ownFinalization(runId, (snapshot, response) ->
                        recordOutcome(parent, frozen, description, snapshot, response))
                        .thenAccept(snapshot -> released.complete(null));
                lifetime.quiescence().whenComplete((ignored, failure) -> {
                    Throwable terminalError = failure;
                    try {
                        if (failure != null) lifetime.fail();
                        stageMessage(child, runId, lifetime);
                    } catch (RuntimeException | Error error) {
                        terminalError = error;
                        lifetime.fail();
                        log.warn("AI_DELEGATED_FINALIZE_FAILED runId={} stage=terminal_persist exception={}",
                                runId, error.getClass().getName());
                    } finally {
                        if (terminalError == null) finalized.complete(null);
                        else finalized.completeExceptionally(terminalError);
                    }
                });
                lifetime.bindRunId(runId);
                lifetime.bindSession(child.sessionId(), null);
                chatTurns.publish(turn.get());
                lifetime.onCancel(lifetime::finishScheduling);
                if (parentRun != null) {
                    var cancellation = parentRun.onCancel(() -> runs.stopInternally(runId));
                    finalized.whenComplete((ignored, error) -> closeCancellation(cancellation));
                }
            };
            var started = runs.startAdmitted(child.sessionId(), source, finalized, () -> lifetime, id -> {
                try {
                    var task = followUp ? writer.followUp(parent, child, frozen, prompt)
                            : writer.create(parent, child.sessionId(), frozen, description, prompt);
                    turn.set(chatTurns.startDelegation(child, parent.sessionId(), id, task));
                    admitted.set(new Task(task.getId(), task.getContent()));
                    if (!followUp) engine.initializeChildTools(child, frozen, toolIds, groupIds);
                } catch (BusinessException | TurnToolContext.OfferTooLarge unavailable) {
                    throw new Rejected(unavailable);
                }
            }, null, registered);
            return result(started);
        } catch (RuntimeException | Error error) {
            lifetime.fail();
            lifetime.cancel();
            lifetime.finishScheduling();
            if (lifetime.runId() == null) {
                // A rollback has no child. A lost commit reply is fenced by the exact run ID.
                finalized.completeExceptionally(error);
                released.complete(null);
            }
            throw error;
        }
    }

    private void stageMessage(AiToolContext child, String runId, OrchestrationRun lifetime) {
        String status = runs.sealOutcome(runId).auditStatus;
        var segment = lifetime.snapshotSegment();
        boolean shell = segment.segments().stream().anyMatch(entry -> ShellInvocationService.isShellTool(entry.getToolName()));
        runs.stageDelegatedMessage(runId, () -> Objects.requireNonNull(shell
                ? writer.complete(child, segment.content(), status, segment.segments())
                : writer.complete(child, segment.content(), status), "Missing delegated message"));
    }

    private Runnable recordOutcome(AiToolContext parent, AgentDefinition frozen, String description,
                                   AiChatRuns.Snapshot snapshot, String response) {
        String notificationId = terminalNotifications.record(
                parent.sessionId(), snapshot.sessionId(), snapshot.runId(), parent.userId(), parent.sourceIp(),
                frozen.getName(), description, snapshot.status(), response);
        return notificationId == null ? null : () -> terminalNotifications.deliverPending(notificationId);
    }

    private static void closeCancellation(AutoCloseable cancellation) {
        try { cancellation.close(); }
        catch (Exception error) { throw new IllegalStateException("Cannot detach parent cancellation", error); }
    }
}
