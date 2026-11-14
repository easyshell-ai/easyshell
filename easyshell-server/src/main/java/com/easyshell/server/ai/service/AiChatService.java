package com.easyshell.server.ai.service;

import com.easyshell.server.ai.chat.SystemPrompts;
import com.easyshell.server.ai.agent.AgentDefinition;
import com.easyshell.server.ai.agent.AgentDefinitionRepository;
import com.easyshell.server.ai.agent.DelegateTaskTool;
import com.easyshell.server.ai.agent.GetTaskResultTool;
import com.easyshell.server.ai.config.AgenticConfigService;
import com.easyshell.server.ai.memory.SessionSummarizer;
import com.easyshell.server.ai.model.dto.AiChatRequest;
import com.easyshell.server.ai.model.entity.AiChatMessage;
import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.model.vo.AiChatMessageVO;
import com.easyshell.server.ai.model.vo.AiChatResponseVO;
import com.easyshell.server.ai.model.vo.AiChatSessionVO;
import com.easyshell.server.ai.orchestrator.AgentEvent;
import com.easyshell.server.ai.orchestrator.OrchestratorEngine;
import com.easyshell.server.ai.orchestrator.OrchestratorRequest;
import com.easyshell.server.ai.orchestrator.OrchestrationRun;
import com.easyshell.server.ai.orchestrator.TokenEstimator;
import com.easyshell.server.ai.repository.AiChatMessageRepository;
import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.ai.security.AiQuotaService;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.ai.tool.*;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.easyshell.server.model.entity.Agent;
import com.easyshell.server.repository.AgentRepository;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.service.AuditLogService;
import com.easyshell.server.service.HostAclService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;

import java.time.format.DateTimeFormatter;
import java.util.*;

@Slf4j
@Service
@RequiredArgsConstructor
public class AiChatService {

    private final ChatModelFactory chatModelFactory;
    private final AiChatSessionRepository sessionRepository;
    private final AiChatMessageRepository messageRepository;
    private final HostListTool hostListTool;
    private final HostTagTool hostTagTool;
    private final ScriptExecuteTool scriptExecuteTool;
    private final SoftwareDetectTool softwareDetectTool;
    private final TaskManageTool taskManageTool;
    private final ScriptManageTool scriptManageTool;
    private final ClusterManageTool clusterManageTool;
    private final MonitoringTool monitoringTool;
    private final AuditQueryTool auditQueryTool;
    private final ScheduledTaskTool scheduledTaskTool;
    private final SubAgentTool subAgentTool;
    private final DelegateTaskTool delegateTaskTool;
    private final GetTaskResultTool getTaskResultTool;
    private final WorkflowDraftTool workflowDraftTool;
    private final SensitiveDataFilter sensitiveDataFilter;
    private final AiQuotaService quotaService;
    private final AuditLogService auditLogService;
    private final AgentRepository agentRepository;
    private final HostAclService hostAclService;
    private final OrchestratorEngine orchestratorEngine;
    private final AgenticConfigService agenticConfigService;
    private final TokenEstimator tokenEstimator;
    private final SessionSummarizer sessionSummarizer;
    private final AgentDefinitionRepository agentDefinitionRepository;
    private final com.easyshell.server.ai.security.AiSessionAccess sessionAccess;
    private final com.easyshell.server.ai.resourcechat.BoundResourceChatRunner boundChatRunner;
    private final com.easyshell.server.ai.security.AiLegacySessionWriter legacyWriter;
    @org.springframework.beans.factory.annotation.Autowired
    private com.easyshell.server.security.LiteUserAccess liteUsers;
    private final java.util.concurrent.ConcurrentHashMap<String,Object> activeSessionActors=new java.util.concurrent.ConcurrentHashMap<>();

    private <T> Flux<T> withSessionActor(String sid, OrchestratorRequest request, String username,
                                        java.util.function.Supplier<Flux<T>> work) {
        return withSessionActor(sid, request, username, work, new java.util.concurrent.CompletableFuture<>());
    }

    private <T> Flux<T> withSessionActor(String sid, OrchestratorRequest request, String username,
                                        java.util.function.Supplier<Flux<T>> work,
                                        java.util.concurrent.CompletableFuture<Void> finalized) {
        return Flux.defer(()->{
            Object lease=new Object();
            if(activeSessionActors.putIfAbsent(sid,lease)!=null)
                return Flux.error(new BusinessException(409,"Session already has an active response"));
            OrchestrationRun run = new OrchestrationRun();
            request.setRun(run);
            run.quiescence().whenComplete((ignored, error) -> {
                try {
                    String content = run.response();
                    var trustedResults = run.trustedToolResults();
                    if (!content.isEmpty() || !trustedResults.isEmpty()) {
                        if (trustedResults.isEmpty()) saveMessage(sid, "assistant", content, null, null);
                        else legacyWriter.saveMessageWithTrustedResults(sid, "assistant", content, null, null, trustedResults);
                    }
                } catch (Exception failure) {
                    run.fail();
                    log.error("AI_RESPONSE_PERSIST_FAILED session={} exceptionClass={}", sid, failure.getClass().getName());
                } finally {
                    try {
                        String status = run.isFailed() ? "failed" : run.isCancelled() ? "cancelled" : "success";
                        auditLogService.logSync(request.getUserId(), username, "AI_CHAT", "ai_chat_session", sid,
                                "AI 对话", request.getSourceIp(), status);
                    } catch (Exception failure) {
                        run.fail();
                        log.error("AI_RESPONSE_AUDIT_FAILED session={} exceptionClass={}", sid, failure.getClass().getName());
                    } finally {
                        activeSessionActors.remove(sid,lease);
                        finalized.complete(null);
                    }
                }
            });
            return Flux.defer(() -> run.call(work::get)).doOnCancel(run::cancel).doOnError(error -> run.fail())
                    .doFinally(signal -> run.finishScheduling());
        });
    }

    private static final DateTimeFormatter FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    public Flux<AgentEvent> chatStream(AiChatRequest request, Long userId, String sourceIp) {
        if (userId == null || userId <= 0) throw new BusinessException(403, "无法确定当前用户身份");
        var admission = sessionAccess.requireChatContext(request.getSessionId(), request.getResourceAgentId(),
                request.getTargetAgentIds(), userId, sourceIp);
        if (admission instanceof com.easyshell.server.ai.security.ChatAdmission.BoundChat bound) {
            String message = sensitiveDataFilter.filter(request.getMessage());
            return boundChatFlux(request, bound, userId, sourceIp, message, null, new java.util.concurrent.CompletableFuture<>());
        }
        AiChatSession existingSession = admission.session();
        requireTargetAccess(request.getTargetAgentIds(), userId);
        quotaService.checkAndIncrement(userId, "chat");

        String filteredMessage = sensitiveDataFilter.filter(request.getMessage());

        final String sid;
        AiChatSession session;

        if (request.getSessionId() == null || request.getSessionId().isBlank()) {
            session = createSession(userId, filteredMessage, request.getProvider());
            sid = session.getId();
            triggerPreviousSessionSummarization(userId, sid);
        } else {
            sid = request.getSessionId();
            session = existingSession;
        }

        String providerKey = request.getProvider() != null ? request.getProvider() : session.getProvider();
        boolean enableTools = request.getEnableTools() == null || request.getEnableTools();


        OrchestratorRequest orchRequest = new OrchestratorRequest();
        orchRequest.setSessionId(sid);
        orchRequest.setUserMessage(filteredMessage);
        orchRequest.setUserId(userId);
        orchRequest.setSourceIp(sourceIp);
        orchRequest.setProvider(providerKey);
        orchRequest.setModel(request.getModel());
        orchRequest.setEnableTools(enableTools);
        orchRequest.setTargetAgentIds(request.getTargetAgentIds());

        // Read orchestrator AgentDefinition to apply its maxIterations and model config
        agentDefinitionRepository.findByNameAndEnabledTrue("orchestrator").ifPresent(orch -> {
            if (orch.getMaxIterations() != null && orch.getMaxIterations() > 0) {
                orchRequest.setMaxIterations(orch.getMaxIterations());
            }
            // Use orchestrator's model config as fallback when request doesn't specify
            if (orchRequest.getProvider() == null || orchRequest.getProvider().isBlank() || "default".equals(orchRequest.getProvider())) {
                if (orch.getModelProvider() != null && !orch.getModelProvider().isBlank()) {
                    orchRequest.setProvider(orch.getModelProvider());
                    orchRequest.setModel(orch.getModelName());
                }
            }
        });

        if (Boolean.TRUE.equals(request.getSkipPlanning())) orchRequest.setSkipPlanning(true);
        if (Boolean.TRUE.equals(request.getPlanConfirmed())) orchRequest.setPlanConfirmed(true);

        String username = liteUsers.requireActive(userId).getUsername();
        var subscriptionAdmission = new com.easyshell.server.ai.security.ChatAdmission.GlobalChat(session);
        return Flux.defer(() -> {
            sessionAccess.revalidateChatContext(subscriptionAdmission, userId, sourceIp);
            OrchestratorRequest subscriptionRequest = orchRequest.subscriptionCopy();
            return withSessionActor(sid,subscriptionRequest,username,()-> {
                    // The finalizer belongs to the run, not to the disconnected subscriber.
                    // withSessionActor releases through this completion, after persistence and audit.
                    saveMessage(sid,"user",filteredMessage,null,null);
                    subscriptionRequest.setHistory(buildMessages(messageRepository.findBySessionIdOrderByCreatedAtAsc(sid),providerKey));
                    return Flux.defer(()->orchestratorEngine.process(subscriptionRequest, subscriptionRequest.getRun()))
                .doOnError(error -> {
                    subscriptionRequest.getRun().fail();
                    log.error("Stream error for session {}: {}", sid, error.getMessage());
                })
                .onErrorResume(error -> {
                    // Emit a final error event and complete gracefully to prevent Servlet error dispatch
                    AgentEvent errorEvent = AgentEvent.error(error.getMessage());
                    return Flux.just(errorEvent);
                });
        });
                });
    }

    public AiChatResponseVO chat(AiChatRequest request, Long userId, String sourceIp) {
        if (userId == null || userId <= 0) throw new BusinessException(403, "无法确定当前用户身份");
        var admission = sessionAccess.requireChatContext(request.getSessionId(), request.getResourceAgentId(),
                request.getTargetAgentIds(), userId, sourceIp);
        if (admission instanceof com.easyshell.server.ai.security.ChatAdmission.BoundChat bound) {
            String message = sensitiveDataFilter.filter(request.getMessage());
            OrchestratorRequest lifetime = new OrchestratorRequest();
            var finalized = new java.util.concurrent.CompletableFuture<Void>();
            List<AgentEvent> events;
            try {
                events = boundChatFlux(request, bound, userId, sourceIp, message, lifetime, finalized).collectList().block();
            } finally {
                if (lifetime.getRun() != null) finalized.join();
            }
            OrchestrationRun run = lifetime.getRun();
            if (run == null || run.isFailed() || run.isCancelled()
                    || events == null || events.stream().anyMatch(event -> event.getType() == AgentEvent.Type.ERROR)) {
                throw new BusinessException(502, "Resource chat failed");
            }
            return AiChatResponseVO.builder().sessionId(bound.session().getId()).content(run.response()).build();
        }
        AiChatSession existingSession = admission.session();
        requireTargetAccess(request.getTargetAgentIds(), userId);
        quotaService.checkAndIncrement(userId, "chat");

        final String sid;
        AiChatSession session;

        if (request.getSessionId() == null || request.getSessionId().isBlank()) {
            session = createSession(userId, request.getMessage(), request.getProvider());
            sid = session.getId();
        } else {
            sid = request.getSessionId();
            session = existingSession;
        }

        Object lease=new Object();
        if(activeSessionActors.putIfAbsent(sid,lease)!=null) throw new BusinessException(409,"Session already has an active response");
        try {
        String filteredMessage = sensitiveDataFilter.filter(request.getMessage());
        saveMessage(sid, "user", filteredMessage, null, null);

        String providerKey = request.getProvider() != null ? request.getProvider() : session.getProvider();
        ChatModel chatModel = chatModelFactory.getChatModel(providerKey, request.getModel());

        List<AiChatMessage> history = messageRepository.findBySessionIdOrderByCreatedAtAsc(sid);
        List<Message> messages = buildMessages(history, providerKey);

        if (request.getTargetAgentIds() != null && !request.getTargetAgentIds().isEmpty()) {
            List<Agent> targetAgents = agentRepository.findAllById(request.getTargetAgentIds());
            if (!targetAgents.isEmpty()) {
                StringBuilder targetContext = new StringBuilder("用户指定了以下目标主机进行操作：\n");
                for (Agent agent : targetAgents) {
                    targetContext.append(String.format("- 主机: %s, IP: %s, 状态: %s, CPU: %.1f%%, 内存: %.1f%%, 磁盘: %.1f%%\n",
                            agent.getHostname(), agent.getIp(),
                            agent.getStatus() != null && agent.getStatus() == 1 ? "在线" : "离线",
                            agent.getCpuUsage() != null ? agent.getCpuUsage() : 0.0,
                            agent.getMemUsage() != null ? agent.getMemUsage() : 0.0,
                            agent.getDiskUsage() != null ? agent.getDiskUsage() : 0.0));
                }
                targetContext.append("\n请优先在这些主机上执行操作。如果需要执行脚本，请使用这些主机的 ID。");
                messages.add(0, new SystemMessage(targetContext.toString()));
            }
        }

        boolean enableTools = request.getEnableTools() == null || request.getEnableTools();
        Object[] tools = enableTools ? getAllTools(userId, sourceIp) : new Object[0];

        ChatClient.Builder clientBuilder = ChatClient.builder(chatModel)
                .defaultSystem(SystemPrompts.OPS_ASSISTANT);
        SynchronousWorkflowDraftResults draftResults = new SynchronousWorkflowDraftResults();

        if (enableTools) {
            clientBuilder.defaultTools(tools);
            clientBuilder.defaultToolCallbacks(draftResults.wrap(getWorkflowDraftCallbacks(userId, sourceIp, sid)));
        }

        ChatClient chatClient = clientBuilder.build();

        String responseText = "";
        boolean responseReceived = false;
        try {
            ChatResponse response = chatClient.prompt().messages(messages).call().chatResponse();
            responseText = response.getResult().getOutput().getText();
            if (responseText == null) responseText = "";
            responseReceived = true;
        } finally {
            var trustedResults = draftResults.results();
            if (!trustedResults.isEmpty()) {
                legacyWriter.saveMessageWithTrustedResults(sid, "assistant", responseText, null, null, trustedResults);
            } else if (responseReceived) {
                saveMessage(sid, "assistant", responseText, null, null);
            }
        }

        auditLogService.log(userId, liteUsers.requireActive(userId).getUsername(),
                "AI_CHAT", "ai_chat_session", sid,
                "AI 对话: " + (filteredMessage.length() > 50 ? filteredMessage.substring(0, 50) + "..." : filteredMessage),
                sourceIp, "success");

        return AiChatResponseVO.builder()
                .sessionId(sid)
                .content(responseText)
                .toolResults(draftResults.results())
                .build();
        } finally { activeSessionActors.remove(sid,lease); }
    }

    /** Both bound transports share the existing lease, run and quiescence finalizer. */
    private Flux<AgentEvent> boundChatFlux(AiChatRequest request,
            com.easyshell.server.ai.security.ChatAdmission.BoundChat admitted,
            Long userId, String sourceIp, String message, OrchestratorRequest synchronousLifetime,
            java.util.concurrent.CompletableFuture<Void> finalized) {
        String provider = request.getProvider() != null ? request.getProvider() : admitted.session().getProvider();
        String model = request.getModel();
        boolean enableTools = request.getEnableTools() == null || request.getEnableTools();
        String sid = admitted.context().sessionId();
        return Flux.defer(() -> {
            sessionAccess.revalidateChatContext(admitted, userId, sourceIp);
            String username = liteUsers.requireActive(userId).getUsername();
            OrchestratorRequest lifetime = synchronousLifetime != null ? synchronousLifetime : new OrchestratorRequest();
            lifetime.setUserId(userId);
            lifetime.setSourceIp(sourceIp);
            lifetime.setSessionId(sid);
            return withSessionActor(sid, lifetime, username, () -> {
                var current = (com.easyshell.server.ai.security.ChatAdmission.BoundChat)
                        sessionAccess.revalidateChatContext(admitted, userId, sourceIp);
                quotaService.checkAndIncrement(userId, "chat");
                saveMessage(sid, "user", message, null, null);
                List<Message> history = new ArrayList<>();
                for (AiChatMessage stored : messageRepository.findBySessionIdOrderByCreatedAtAsc(sid)) {
                    String text = sensitiveDataFilter.filter(stored.getContent() == null ? "" : stored.getContent());
                    if ("user".equals(stored.getRole())) history.add(new UserMessage(text));
                    else if ("assistant".equals(stored.getRole())) history.add(new AssistantMessage(text));
                }
                var runnerRequest = new com.easyshell.server.ai.resourcechat.BoundResourceChatRunner.Request(
                        current.context(), provider, model, history, enableTools,
                        com.easyshell.server.ai.resourcechat.BoundResourceChatRunner.Limits.defaults());
                return Flux.defer(() -> boundChatRunner.stream(runnerRequest, lifetime.getRun()))
                        .doOnNext(event -> { if (event.getType() == AgentEvent.Type.ERROR) lifetime.getRun().fail(); })
                        .onErrorResume(error -> {
                            lifetime.getRun().fail();
                            return Flux.just(AgentEvent.error("Resource chat failed"));
                        });
            }, finalized);
        });
    }

    private Object[] getAllTools(Long userId, String sourceIp) {
        return new Object[]{
                hostListTool.forUser(userId, sourceIp), hostTagTool.forUser(userId, sourceIp), scriptExecuteTool.forUser(userId, sourceIp), softwareDetectTool.forUser(userId, sourceIp),
                taskManageTool.forUser(userId, sourceIp), scriptManageTool.forUser(userId, sourceIp), clusterManageTool.forUser(userId, sourceIp),
                monitoringTool.forUser(userId, sourceIp), auditQueryTool.forUser(userId, sourceIp), scheduledTaskTool.forUser(userId, sourceIp), subAgentTool,
                delegateTaskTool.forUser(userId, sourceIp), getTaskResultTool.forUser(userId, sourceIp)
        };
    }

    private ToolCallback[] getWorkflowDraftCallbacks(Long userId, String sourceIp, String sessionId) {
        if (sessionId == null || sessionId.isBlank()) return new ToolCallback[0];
        return workflowDraftTool.callbacks(
                new AiToolContext(userId, sourceIp, sessionId, new AiToolContext.Global()));
    }

    private void requireTargetAccess(List<String> ids, Long userId) {
        liteUsers.requireActive(userId);
        if (ids == null) return;
        for (String id : ids) {
            if (!hostAclService.allowed(userId, id, HostAclService.Permission.VIEW))
                throw new BusinessException(403, "无权访问目标主机");
        }
    }

    public List<AiChatSessionVO> listSessions(Long userId) {
        liteUsers.requireActive(userId);
        return sessionRepository.findAll(org.springframework.data.domain.Sort.by(org.springframework.data.domain.Sort.Direction.DESC, "updatedAt")).stream()
                .filter(session -> session.getMode() == com.easyshell.server.ai.team.entity.TeamTypes.SessionMode.DIRECT
                        && session.getTeamSchemaVersion() == null && session.getTeamEnabledAt() == null)
                .map(AiChatService::toSessionVO)
                .toList();
    }

    public List<AiChatMessageVO> getSessionMessages(String sessionId, Long userId) {
        requireSessionOwner(sessionId, userId);
        return messageRepository.findBySessionIdOrderByCreatedAtAsc(sessionId).stream()
                .filter(msg -> !"system".equals(msg.getRole()))
                .map(this::toMessageVO)
                .toList();
    }

    /**
     * Historical access for any active Lite user; attribution is not an ACL.
     */
    public AiChatSession requireSessionOwner(String sessionId, Long userId) {
        return sessionAccess.requireReadable(sessionId, userId);
    }

    public AiChatSession requireSessionRunnable(String sessionId, Long userId) {
        return sessionAccess.requireRunnable(sessionId, userId);
    }

    public void deleteSession(String sessionId, Long userId) {
        sessionAccess.requireRunnable(sessionId, userId);
        legacyWriter.deleteSession(sessionId, () -> {
            if(activeSessionActors.containsKey(sessionId)) throw new BusinessException(409,"Session has an active response");
        });
    }

    private AiChatSession createSession(Long userId, String firstMessage, String provider) {
        AiChatSession session = new AiChatSession();
        session.setId("chat_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16));
        session.setUserId(userId);
        session.setTitle(firstMessage.length() > 50 ? firstMessage.substring(0, 50) + "..." : firstMessage);
        session.setProvider(provider != null ? provider : "default");
        session.setMessageCount(0);
        return sessionRepository.save(session);
    }

    private void saveMessage(String sessionId, String role, String content, String toolCallId, String toolName) {
        legacyWriter.saveMessage(sessionId, role, content, toolCallId, toolName);
    }

    public void saveProcessData(String sessionId, Long userId, String processData) {
        sessionAccess.requireRunnable(sessionId, userId);

        AiChatMessage lastAssistant = findLastAssistantMessageWithRetry(sessionId);
        
        if (lastAssistant != null) {
            legacyWriter.saveProcessData(sessionId, lastAssistant.getId(), processData);
            log.debug("Saved processData for message {} in session {}", lastAssistant.getId(), sessionId);
        } else {
            log.warn("No assistant message found to save processData for session {}", sessionId);
        }
    }

    private AiChatMessage findLastAssistantMessageWithRetry(String sessionId) {
        final int MAX_RETRIES = 3;
        final int RETRY_DELAY_MS = 500;
        
        for (int attempt = 0; attempt < MAX_RETRIES; attempt++) {
            List<AiChatMessage> messages = messageRepository.findBySessionIdOrderByCreatedAtAsc(sessionId);
            for (int i = messages.size() - 1; i >= 0; i--) {
                if ("assistant".equals(messages.get(i).getRole())) {
                    return messages.get(i);
                }
            }
            if (attempt < MAX_RETRIES - 1) {
                try {
                    Thread.sleep(RETRY_DELAY_MS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
        return null;
    }

    private List<Message> buildMessages(List<AiChatMessage> history, String provider) {
        int contextWindow = chatModelFactory.getContextWindowSize(provider);
        double reserveRatio = agenticConfigService.getDouble("ai.context.response-reserve-ratio", 0.3);
        int tokenBudget = (int) (contextWindow * (1.0 - reserveRatio));

        int systemTokens = tokenEstimator.estimate(SystemPrompts.OPS_ASSISTANT);
        int remainingBudget = tokenBudget - systemTokens;

        List<Message> allMessages = new ArrayList<>();
        for (AiChatMessage msg : history) {
            String content = msg.getContent();
            if ("tool".equals(msg.getRole()) || msg.getToolCallId() != null) {
                content = truncateToolResult(content);
            }
            switch (msg.getRole()) {
                case "user" -> allMessages.add(new UserMessage(content));
                case "assistant" -> allMessages.add(new AssistantMessage(content));
                case "system" -> allMessages.add(new SystemMessage(content));
            }
        }

        if (allMessages.isEmpty()) return allMessages;

        int totalTokens = allMessages.stream()
                .mapToInt(tokenEstimator::estimateMessage)
                .sum();

        if (totalTokens <= remainingBudget) {
            return allMessages;
        }

        LinkedList<Message> result = new LinkedList<>();
        int usedTokens = 0;

        Message lastMessage = allMessages.get(allMessages.size() - 1);
        int lastTokens = tokenEstimator.estimateMessage(lastMessage);
        result.addFirst(lastMessage);
        usedTokens += lastTokens;

        for (int i = allMessages.size() - 2; i >= 0; i--) {
            Message msg = allMessages.get(i);
            int msgTokens = tokenEstimator.estimateMessage(msg);
            if (usedTokens + msgTokens > remainingBudget) break;
            result.addFirst(msg);
            usedTokens += msgTokens;
        }

        log.info("Context window: kept {}/{} messages, ~{} tokens (window: {})",
                result.size(), allMessages.size(), usedTokens + systemTokens, contextWindow);

        return new ArrayList<>(result);
    }

    private String truncateToolResult(String content) {
        if (content == null) return "";
        int maxLength = agenticConfigService.getInt("ai.context.tool-result-max-length", 3000);
        if (content.length() <= maxLength) return content;

        int headLength = (int) (maxLength * 0.6);
        int tailLength = (int) (maxLength * 0.3);
        return content.substring(0, headLength)
                + "\n...[truncated]...\n"
                + content.substring(content.length() - tailLength);
    }

    static AiChatSessionVO toSessionVO(AiChatSession session) {
        return AiChatSessionVO.builder()
                .id(session.getId())
                .resourceAgentId(session.getResourceAgentId())
                .mode(session.getMode())
                .teamManaged(session.getTeamSchemaVersion() != null || session.getTeamEnabledAt() != null)
                .teamSchemaVersion(session.getTeamSchemaVersion())
                .teamEnabledAt(session.getTeamEnabledAt() != null ? session.getTeamEnabledAt().format(FMT) : null)
                .archivedAt(session.getArchivedAt() != null ? session.getArchivedAt().format(FMT) : null)
                .revision(session.getRevision())
                .title(session.getTitle())
                .provider(session.getProvider())
                .messageCount(session.getMessageCount())
                .createdAt(session.getCreatedAt() != null ? session.getCreatedAt().format(FMT) : null)
                .updatedAt(session.getUpdatedAt() != null ? session.getUpdatedAt().format(FMT) : null)
                .build();
    }

    private AiChatMessageVO toMessageVO(AiChatMessage msg) {
        return AiChatMessageVO.builder()
                .id(msg.getId())
                .sessionId(msg.getSessionId())
                .role(msg.getRole())
                .content(msg.getContent())
                .toolName(msg.getToolName())
                .processData(msg.getProcessData())
                .serverToolResultsJson(msg.getServerToolResultsJson())
                .createdAt(msg.getCreatedAt() != null ? msg.getCreatedAt().format(FMT) : null)
                .build();
    }

    private void triggerPreviousSessionSummarization(Long userId, String currentSessionId) {
        try {
            List<AiChatSession> userSessions = sessionRepository.findByUserIdOrderByUpdatedAtDesc(userId);
            int triggered = 0;
            for (AiChatSession s : userSessions) {
                if (!com.easyshell.server.ai.security.AiSessionAccess.isLegacyWritable(s)) continue;
                if (s.getResourceAgentId() != null) continue;
                if (s.getId().equals(currentSessionId)) continue;
                if (Boolean.TRUE.equals(s.getSummaryGenerated())) continue;
                if (s.getMessageCount() != null && s.getMessageCount() >= 3) {
                    log.info("[Memory] Triggering summarization for session {} (user={}, msgCount={})",
                            s.getId(), userId, s.getMessageCount());
                    sessionSummarizer.summarizeSession(s.getId(), userId);
                    triggered++;
                }
            }
            if (triggered > 0) {
                log.info("[Memory] Triggered summarization for {} sessions (user={})", triggered, userId);
            }
        } catch (Exception e) {
            log.warn("[Memory] Failed to trigger session summarization for user {}: {}", userId, e.getMessage());
        }
    }

    public int triggerAllSessionSummarization(Long userId) {
        liteUsers.requireActive(userId);
        List<AiChatSession> userSessions = sessionRepository.findAll();
        int triggered = 0;
        for (AiChatSession s : userSessions) {
            if (!com.easyshell.server.ai.security.AiSessionAccess.isLegacyWritable(s)) continue;
            if (s.getResourceAgentId() != null) continue;
            if (s.getUserId() == null || s.getUserId() <= 0) continue;
            if (Boolean.TRUE.equals(s.getSummaryGenerated())) continue;
            if (s.getMessageCount() != null && s.getMessageCount() >= 3) {
                log.info("[Memory] Manual trigger: summarizing session {} (user={}, msgCount={})",
                        s.getId(), s.getUserId(), s.getMessageCount());
                sessionSummarizer.summarizeSession(s.getId(), s.getUserId());
                triggered++;
            }
        }
        log.info("[Memory] Manual trigger: {} sessions queued for summarization", triggered);
        return triggered;
    }

    public void triggerSessionSummarization(String sessionId, Long userId) {
        var session=requireSessionRunnable(sessionId,userId);
        sessionSummarizer.summarizeSession(sessionId, session.getUserId());
    }
}
