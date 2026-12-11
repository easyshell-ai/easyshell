package com.easyshell.server.workflow.node;

import com.easyshell.server.ai.service.ChatModelFactory;
import com.easyshell.server.workflow.engine.NodeCancelledException;
import com.easyshell.server.workflow.engine.NodeFailedException;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;

import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Shared LLM and classifier call boundary: model resolution, dedicated workflow
 * AI pool, timeouts, and error codes.
 *
 * <p>Only calls the model, with no dispatch or execution authority dependencies.
 * ai-analyze retains its Workflow 2.0 implementation.</p>
 */
final class WorkflowAiCaller {

    /** Hard limit for one AI call: the model HTTP read timeout is 180 seconds, and the node must not wait longer. */
    static final int MAX_WAIT_SECONDS = 180;

    private final ChatModelFactory chatModelFactory;
    private final ExecutorService aiPool;

    WorkflowAiCaller(ChatModelFactory chatModelFactory,
                     ExecutorService aiPool) {
        this.chatModelFactory = chatModelFactory;
        this.aiPool = aiPool;
    }

    /** Null provider, model, or temperature selects the corresponding default. */
    ChatModel resolveModel(String provider, String model, Double temperature) {
        try {
            ChatModel chatModel = chatModelFactory.getChatModel(
                    blankToNull(provider), blankToNull(model), temperature);
            if (chatModel == null) {
                throw new NodeFailedException("AI_UNAVAILABLE", "AI 模型不可用：未配置默认 Provider");
            }
            return chatModel;
        } catch (NodeFailedException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new NodeFailedException("AI_UNAVAILABLE",
                    "AI 模型不可用: " + e.getClass().getSimpleName(), e);
        }
    }

    /**
     * Call the model on workflowAiPool and wait for the result.
     */
    String call(ChatModel chatModel,
                String systemPrompt, String userPrompt, int waitSec, int maxWaitSeconds) {
        int boundedWait = Math.max(1, Math.min(waitSec, maxWaitSeconds));
        Future<String> future;
        try {
            future = aiPool.submit(() -> callModel(chatModel, systemPrompt, userPrompt));
        } catch (RejectedExecutionException e) {
            throw new NodeFailedException("AI_UNAVAILABLE", "AI 线程池繁忙，请稍后重试");
        }

        try {
            return future.get(boundedWait, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            future.cancel(true);
            throw new NodeFailedException("AI_TIMEOUT", "AI 调用超过 " + boundedWait + " 秒");
        } catch (InterruptedException e) {
            future.cancel(true);
            Thread.currentThread().interrupt();
            throw new NodeCancelledException("AI 调用等待被中断");
        } catch (CancellationException e) {
            throw new NodeCancelledException("AI 调用已被取消");
        } catch (ExecutionException e) {
            Throwable cause = e.getCause() == null ? e : e.getCause();
            if (cause instanceof NodeFailedException failed) {
                throw failed;
            }
            if (cause instanceof CancellationException) {
                throw new NodeCancelledException("AI 调用已被取消");
            }
            throw new NodeFailedException("AI_UNAVAILABLE",
                    "AI 调用失败: " + cause.getClass().getSimpleName(), cause);
        }
    }

    private String callModel(ChatModel chatModel, String systemPrompt, String userPrompt) {
        Prompt prompt = new Prompt(List.of(
                new SystemMessage(systemPrompt),
                new UserMessage(userPrompt)));
        ChatResponse response = chatModel.call(prompt);
        if (response == null || response.getResult() == null
                || response.getResult().getOutput() == null) {
            throw new NodeFailedException("AI_EMPTY_RESPONSE", "AI 返回空响应");
        }
        String text = response.getResult().getOutput().getText();
        if (text == null || text.isBlank()) {
            throw new NodeFailedException("AI_EMPTY_RESPONSE", "AI 返回空结果");
        }
        return text;
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() || "default".equals(value) ? null : value;
    }
}
