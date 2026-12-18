package com.easyshell.server.ai.channel;

import com.easyshell.server.ai.orchestrator.InquiryExecution;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.repository.UserRepository;
import com.easyshell.server.service.AuditLogService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class BoundChannelChatServiceTest {
    private final ChannelIdentityProperties properties = new ChannelIdentityProperties();
    private final ChannelIdentityProperties.Binding binding = new ChannelIdentityProperties.Binding();
    private final UserRepository users = mock(UserRepository.class);
    private final InquiryExecution execution = mock(InquiryExecution.class);
    private final AuditLogService audit = mock(AuditLogService.class);
    private final User user = new User();
    private final BoundChannelChatService service = new BoundChannelChatService(properties, users, execution,
            new SensitiveDataFilter(), audit);

    @BeforeEach void setup() {
        user.setStatus(1);
        when(users.findById(7L)).thenReturn(Optional.of(user));
        binding.setChannel("telegram");
        binding.setExternalId("12345");
        binding.setUserId(7L);
        properties.setBindings(List.of(binding));
    }

    @Test void onlyFilteredTextReachesThePrivateTurnAndNoContentReachesTheAudit() {
        properties.setEnabled(true);
        when(execution.channel(anyString(), eq(7L), eq("token=***"), any())).thenReturn("password=synthetic");
        var reply = service.reply("telegram", "12345", "token=synthetic", () -> true);
        assertEquals("password=***", reply.authorizedText());
        user.setStatus(0);
        assertThrows(BusinessException.class, reply::authorizedText);
        verify(audit, times(2)).logSync(eq(7L), eq("account:7"), eq("AI_CHANNEL_CHAT"), eq("channel_run"),
                anyString(), eq("telegram"), isNull(), anyString());
    }

    @Test void defaultDisabledDuplicateBindingsAndDisplayNamesNeverInvokeAi() {
        assertThrows(BusinessException.class, () -> service.reply("telegram", "12345", "hello", () -> true));
        properties.setEnabled(true);
        assertThrows(BusinessException.class, () -> service.reply("telegram", "12345", "hello", null));
        properties.setBindings(List.of(binding, binding));
        assertThrows(BusinessException.class, () -> service.reply("telegram", "12345", "hello", () -> true));
        assertThrows(BusinessException.class, () -> service.reply("telegram", "admin-name", "hello", () -> true));
        for (String unsupported : List.of("slack", "feishu", "dingtalk", "wechat-work")) {
            binding.setChannel(unsupported);
            properties.setBindings(List.of(binding));
            assertThrows(BusinessException.class, () -> service.reply(unsupported, "12345", "hello", () -> true));
        }
        verifyNoInteractions(users, execution, audit);
    }

    @Test void discordBindingIncludesTheDestination() {
        properties.setEnabled(true);
        binding.setChannel("discord");
        binding.setExternalId("111:222");
        assertThrows(BusinessException.class, () -> service.reply("discord", "333:222", "hello", () -> true));
        assertThrows(BusinessException.class, () -> service.reply("discord", "222", "hello", () -> true));
        verifyNoInteractions(users, execution);
        when(execution.channel(anyString(), eq(7L), eq("hello"), any())).thenReturn("reply");
        assertEquals("reply", service.reply("discord", "111:222", "hello", () -> true).authorizedText());
    }

    @ParameterizedTest @ValueSource(strings = {"disabled", "rebound", "revoked", "removed"})
    void revocationDuringGenerationDiscardsTheAnswer(String change) {
        properties.setEnabled(true);
        when(users.findById(8L)).thenReturn(Optional.of(user));
        when(execution.channel(anyString(), eq(7L), anyString(), any())).thenAnswer(call -> {
            call.getArgument(3, Runnable.class).run();
            switch (change) {
                case "disabled" -> properties.setEnabled(false);
                case "rebound" -> binding.setUserId(8L);
                case "revoked" -> user.setStatus(0);
                case "removed" -> properties.setBindings(List.of());
            }
            return "private";
        });
        assertEquals("CHANNEL_NOT_AUTHORIZED", assertThrows(BusinessException.class,
                () -> service.reply("telegram", "12345", "hello", () -> true)).getErrorCode());
    }

    @Test void failedMaskingAndEmptyAnswersAreNotDelivered() {
        properties.setEnabled(true);
        assertThrows(BusinessException.class, () -> service.reply("telegram", "12345", "{bad", () -> true));
        verifyNoInteractions(execution);
        when(execution.channel(anyString(), eq(7L), anyString(), any())).thenReturn("", "[broken");
        for (int i = 0; i < 2; i++) assertThrows(BusinessException.class,
                () -> service.reply("telegram", "12345", "hi", () -> true));
    }
}
