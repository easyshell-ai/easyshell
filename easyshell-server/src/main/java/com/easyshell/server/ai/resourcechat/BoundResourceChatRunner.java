package com.easyshell.server.ai.resourcechat;

import com.easyshell.server.ai.orchestrator.AgentEvent;
import com.easyshell.server.ai.orchestrator.OrchestrationRun;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import org.springframework.ai.chat.messages.Message;
import reactor.core.publisher.Flux;

import java.time.Duration;
import java.util.List;
import java.util.Objects;

/**
 * Internal read-only runner. The caller owns DB binding, messages, session lease and audit.
 * CONTENT is emitted once after successful completion and whole-response masking; cancellation
 * or failure discards buffered content. Quiescence tracks runner work, admitted tool callbacks,
 * and admitted local model observers. Cancellation requests publisher disposal; it cannot prove
 * upstream provider work or a remote HTTP request has exited. No remote-exit guarantee is made.
 */
public interface BoundResourceChatRunner {
    Flux<AgentEvent> stream(Request request, OrchestrationRun run);

    /** Uses exactly the same model/tool loop as streaming; errors are retained in the event list. */
    default List<AgentEvent> collect(Request request, OrchestrationRun run) {
        return stream(request, run).collectList().block();
    }

    record Request(AiToolContext context, String provider, String model, List<Message> history,
                   boolean enableTools, Limits limits) {
        public Request {
            Objects.requireNonNull(context);
            if (!(context.scope() instanceof AiToolContext.Resource)) {
                throw new IllegalArgumentException("Bound resource context required");
            }
            history = List.copyOf(history);
            Objects.requireNonNull(limits);
        }
    }

    record Limits(int maxIterations, int maxToolCalls, int maxConsecutiveErrors,
                  int maxModelCharacters, int maxArgumentCharacters, int maxResultCharacters,
                  int maxHistoryCharacters, Duration modelTimeout) {
        public Limits {
            if (maxIterations < 1 || maxIterations > 100 || maxToolCalls < 1 || maxToolCalls > 100
                    || maxConsecutiveErrors < 1 || maxConsecutiveErrors > 10
                    || maxModelCharacters < 1 || maxModelCharacters > 100_000
                    || maxArgumentCharacters < 1 || maxArgumentCharacters > 16_000
                    || maxResultCharacters < 1 || maxResultCharacters > 100_000
                    || maxHistoryCharacters < 1 || maxHistoryCharacters > 200_000
                    || modelTimeout == null || modelTimeout.isZero() || modelTimeout.isNegative()
                    || modelTimeout.compareTo(Duration.ofMinutes(5)) > 0) {
                throw new IllegalArgumentException("Invalid bound chat limits");
            }
        }

        public static Limits defaults() {
            return new Limits(100, 100, 3, 32_000, 8_000, 32_000, 64_000, Duration.ofSeconds(120));
        }
    }
}
