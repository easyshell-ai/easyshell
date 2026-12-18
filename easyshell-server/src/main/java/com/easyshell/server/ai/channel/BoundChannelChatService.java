package com.easyshell.server.ai.channel;

import com.easyshell.server.ai.orchestrator.InquiryExecution;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.repository.UserRepository;
import com.easyshell.server.service.AuditLogService;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;

import java.util.UUID;
import java.util.function.BooleanSupplier;

/** A private provider subject authorizes one text exchange, never a shared transcript. */
@Service
public class BoundChannelChatService {
    private final ChannelIdentityProperties properties;
    private final UserRepository users;
    private final InquiryExecution execution;
    private final SensitiveDataFilter filter;
    private final AuditLogService audit;

    public BoundChannelChatService(ChannelIdentityProperties properties, UserRepository users,
                                   @Lazy InquiryExecution execution, SensitiveDataFilter filter, AuditLogService audit) {
        this.properties = properties;
        this.users = users;
        this.execution = execution;
        this.filter = filter;
        this.audit = audit;
    }

    @FunctionalInterface
    public interface Reply {
        String authorizedText();
    }

    public Reply reply(String channel, String subject, String message, BooleanSupplier destinationAuthorized) {
        if (destinationAuthorized == null) throw denied();
        long actor = requireActor(channel, subject);
        if (message == null || message.length() > 16000) throw BusinessException.coded(400, "CHANNEL_INVALID_INPUT");
        var input = filter.evidence(message);
        if (!input.retained()) throw BusinessException.coded(400, "CHANNEL_INVALID_INPUT");
        Runnable checkActor = () -> {
            if (actor != requireActor(channel, subject)) throw denied();
        };
        String id = UUID.randomUUID().toString();
        record(actor, channel, id, "admitted");
        try {
            var output = filter.evidence(execution.channel(id, actor, input.text(), () -> {
                if (!destinationAuthorized.getAsBoolean()) throw denied();
                // The provider lookup may have blocked across a binding or account change.
                checkActor.run();
            }));
            if (!output.retained()) throw BusinessException.coded(502, "CHANNEL_INVALID_ANSWER");
            checkActor.run();
            record(actor, channel, id, "completed");
            return () -> {
                checkActor.run();
                return output.text();
            };
        } catch (RuntimeException failure) {
            record(actor, channel, id, "failed");
            throw failure;
        }
    }

    private long requireActor(String channel, String subject) {
        if (!properties.isEnabled() || channel == null || subject == null || subject.length() > 65) throw denied();
        boolean valid = switch (channel) {
            case "telegram" -> subject.matches("[1-9][0-9]{0,31}");
            case "discord" -> subject.matches("[1-9][0-9]{0,31}:[1-9][0-9]{0,31}");
            default -> false;
        };
        var bindings = properties.getBindings();
        if (!valid || bindings == null || bindings.size() > 256) throw denied();
        Long actor = null;
        for (var binding : bindings) {
            if (binding == null || !channel.equals(binding.getChannel()) || !subject.equals(binding.getExternalId())) continue;
            if (actor != null || binding.getUserId() == null || binding.getUserId() <= 0) throw denied();
            actor = binding.getUserId();
        }
        if (actor == null || users.findById(actor).filter(user -> Integer.valueOf(1).equals(user.getStatus())).isEmpty()) {
            throw denied();
        }
        return actor;
    }

    private void record(long actor, String channel, String id, String state) {
        audit.logSync(actor, "account:" + actor, "AI_CHANNEL_CHAT", "channel_run", id, channel, null, state);
    }

    private static BusinessException denied() {
        return BusinessException.coded(403, "CHANNEL_NOT_AUTHORIZED");
    }
}
