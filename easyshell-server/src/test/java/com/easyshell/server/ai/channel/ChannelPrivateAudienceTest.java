package com.easyshell.server.ai.channel;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.easyshell.server.ai.orchestrator.InquiryExecution;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.repository.UserRepository;
import com.easyshell.server.service.AuditLogService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Queue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ChannelPrivateAudienceTest {
    private static final String TELEGRAM_UPDATE = """
            {"ok":true,"result":[{"update_id":11,"message":{"chat":{"id":123,"type":"private"},
            "from":{"id":123,"is_bot":false,"username":"mutable"},"text":"hello"}}]}""";
    private static final String PRIVATE_CHAT = """
            {"ok":true,"result":{"id":123,"type":"private"}}""";
    private static final String DISCORD_MESSAGES = """
            [{"channel_id":"111","id":"10","author":{"id":"222"},"content":"hello"}]""";
    private static final String DIRECT = """
            {"id":"111","type":1,"recipients":[{"id":"222"}]}""";

    private final ChannelMessageRouter router = mock(ChannelMessageRouter.class);
    private final TelegramBotService telegram = new TelegramBotService(router, new ObjectMapper());
    private final DiscordBotService discord = new DiscordBotService(router);
    private final List<String> requests = new ArrayList<>();
    private final Queue<Runnable> queued = new ArrayDeque<>();
    private final ExecutorService workers = mock(ExecutorService.class);
    private final InquiryExecution execution = mock(InquiryExecution.class);
    private final AuditLogService audit = mock(AuditLogService.class);

    @BeforeEach
    void configure() {
        var settings = new ChannelMessageRouterTest.Channels();
        settings.set("telegram", "bot-token", "token");
        settings.set("discord", "bot-token", "token");
        settings.set("telegram", "allowed-chat-ids", "123");
        settings.set("discord", "allowed-channel-ids", "111,333");
        when(router.settings(anyString())).thenAnswer(call -> settings.router.settings(call.getArgument(0)));
        when(router.getConfigValue("ai.channel.telegram.enabled")).thenReturn("true");
        when(router.getConfigValue("ai.channel.telegram.allowed-chat-ids")).thenReturn("123");
        when(router.decryptConfig("ai.channel.telegram.bot-token")).thenReturn("token");
        when(router.getConfigValue("ai.channel.discord.enabled")).thenReturn("true");
        when(router.getConfigValue("ai.channel.discord.allowed-channel-ids")).thenReturn("111,333");
        when(router.decryptConfig("ai.channel.discord.bot-token")).thenReturn("token");
        doAnswer(call -> queued.add(call.getArgument(0, Runnable.class))).when(workers).execute(any());
    }

    @Test
    void telegramDestinationRevocationAtInferenceAdmissionPreventsModelUse() throws Exception {
        bind("telegram", "123");
        when(execution.channel(anyString(), eq(7L), eq("hello"), any())).thenAnswer(call -> {
            when(router.getConfigValue("ai.channel.telegram.allowed-chat-ids")).thenReturn("");
            call.getArgument(3, Runnable.class).run();
            return fail("Model called after the chat was removed");
        });
        telegram.activate("token", client(TELEGRAM_UPDATE), workers).poll();
        queued.remove().run();
        verify(execution).channel(anyString(), eq(7L), eq("hello"), notNull());
        verify(audit).logSync(eq(7L), anyString(), anyString(), anyString(), anyString(), eq("telegram"), isNull(), eq("failed"));
        assertEquals(1, requests.size());
    }

    @Test
    void discordRecipientChangeAtInferenceAdmissionPreventsModelUse() {
        bind("discord", "111:222");
        when(execution.channel(anyString(), eq(7L), eq("hello"), any())).thenAnswer(call -> {
            call.getArgument(3, Runnable.class).run();
            return fail("Model called after the DM recipient changed");
        });
        discordMessage(DIRECT, DIRECT.replace("222", "555"));
        verify(execution).channel(anyString(), eq(7L), eq("hello"), notNull());
        verify(audit).logSync(eq(7L), anyString(), anyString(), anyString(), anyString(), eq("discord"), isNull(), eq("failed"));
        assertEquals(4, requests.size());
    }

    @ParameterizedTest
    @ValueSource(strings = {"telegram", "discord"})
    void actorReboundDuringFinalConfigurationReadCannotReceiveTheReply(String channel) throws Exception {
        boolean isTelegram = channel.equals("telegram");
        String subject = isTelegram ? "123" : "111:222";
        var binding = bind(channel, subject);
        var answerReady = new AtomicBoolean();
        var metadataRead = new AtomicBoolean();
        when(execution.channel(anyString(), eq(7L), eq("hello"), any())).thenAnswer(call -> {
            call.getArgument(3, Runnable.class).run();
            answerReady.set(true);
            return "private answer";
        });
        String key = isTelegram ? "ai.channel.telegram.allowed-chat-ids" : "ai.channel.discord.allowed-channel-ids";
        when(router.getConfigValue(key)).thenAnswer(call -> {
            if (metadataRead.get()) binding.setUserId(8L);
            return isTelegram ? "123" : "111";
        });
        WebClient client = (isTelegram ? client(TELEGRAM_UPDATE, PRIVATE_CHAT, PRIVATE_CHAT)
                : client("[]", DISCORD_MESSAGES, DIRECT, DIRECT, DIRECT)).mutate().filter((request, next) ->
                next.exchange(request).doOnNext(response -> {
                    if (answerReady.get()) metadataRead.set(true);
                })).build();
        if (isTelegram) telegram.activate("token", client, workers).poll();
        else {
            var generation = discord.activate("token", client, workers);
            generation.poll("111");
            generation.poll("111");
        }
        queued.remove().run();
        verify(audit).logSync(eq(7L), anyString(), anyString(), anyString(), anyString(), eq(channel), isNull(), eq("completed"));
        assertEquals(8L, binding.getUserId());
        assertTrue(requests.stream().noneMatch(r -> r.startsWith("POST")));
    }

    private ChannelIdentityProperties.Binding bind(String channel, String subject) {
        var properties = new ChannelIdentityProperties();
        var binding = new ChannelIdentityProperties.Binding();
        binding.setUserId(7L);
        binding.setChannel(channel);
        binding.setExternalId(subject);
        properties.setEnabled(true);
        properties.setBindings(List.of(binding));
        var users = mock(UserRepository.class);
        var user = new User();
        user.setStatus(1);
        when(users.findById(7L)).thenReturn(Optional.of(user));
        when(users.findById(8L)).thenReturn(Optional.of(user));
        var service = new BoundChannelChatService(properties, users, execution, new SensitiveDataFilter(), audit);
        ReflectionTestUtils.setField(router, "boundChat", service);
        doCallRealMethod().when(router).routeMessage(any(), any(), any(), any());
        return binding;
    }

    @Test
    void telegramSkipsRepliesToEitherReportAndAcceptsTheSameTextIndependently() throws Exception {
        bind("telegram", "123");
        String update = """
                {"update_id":%d,"message":{"chat":{"id":123,"type":"private"},"from":{"id":123,"is_bot":false},
                "text":"Explain report 42"%s}}""";
        String replies = "{\"ok\":true,\"result\":[" + String.join(",",
                update.formatted(1, ",\"reply_to_message\":{\"message_id\":71,\"text\":\"Report 41\"}"),
                update.formatted(2, ",\"reply_to_message\":{\"message_id\":72,\"text\":\"Report 42\"}"),
                update.formatted(3, ",\"external_reply\":{\"message_id\":71}"),
                update.formatted(4, ",\"quote\":{\"text\":\"Report 42\"}"),
                update.formatted(5, ",\"reply_to_story\":{\"id\":72}"),
                update.formatted(6, ",\"reply_to_checklist_task_id\":1"),
                update.formatted(7, ",\"reply_to_message\":null")) + "]}";
        String plain = "{\"ok\":true,\"result\":[" + update.formatted(8, "") + "]}";
        var generation = telegram.activate("token", client(replies, plain, PRIVATE_CHAT, PRIVATE_CHAT,
                "{\"ok\":true,\"result\":{\"message_id\":73}}"), workers);
        generation.poll();
        assertRepliesIgnored();
        generation.poll();
        runIndependentInquiry();
        assertEquals(List.of("GET /getUpdates?offset=0&timeout=30", "GET /getUpdates?offset=8&timeout=30",
                "GET /getChat?chat_id=123", "GET /getChat?chat_id=123", "POST /sendMessage"), requests);
    }

    @Test
    void discordSkipsRepliesToEitherReportAndAcceptsTheSameTextIndependently() {
        bind("discord", "111:222");
        String message = """
                {"channel_id":"111","id":"%d","author":{"id":"222"},"content":"Explain report 42",%s}""";
        String replies = "[" + String.join(",",
                message.formatted(77, "\"type\":19"),
                message.formatted(76, "\"referenced_message\":null"),
                message.formatted(75, "\"message_reference\":{\"message_id\":\"71\"}"),
                message.formatted(74, "\"referenced_message\":{\"id\":\"72\",\"content\":\"Report 42\"}"),
                message.formatted(73, "\"referenced_message\":{\"id\":\"71\",\"content\":\"Report 41\"}")) + "]";
        String plain = "[" + message.formatted(78, "\"type\":0") + "]";
        var generation = discord.activate("token", client("[]", replies, plain, DIRECT, DIRECT, DIRECT,
                "{\"id\":\"79\"}"), workers);
        generation.poll("111");
        generation.poll("111");
        assertRepliesIgnored();
        generation.poll("111");
        runIndependentInquiry();
        assertEquals(List.of("GET /channels/111/messages?limit=1", "GET /channels/111/messages?after=0&limit=50",
                "GET /channels/111/messages?after=77&limit=50", "GET /channels/111", "GET /channels/111",
                "GET /channels/111", "POST /channels/111/messages"), requests);
    }

    private void assertRepliesIgnored() {
        assertTrue(queued.isEmpty());
        verify(router, never()).routeMessage(any(), any(), any(), any());
        verifyNoInteractions(execution, audit);
        assertTrue(requests.stream().noneMatch(request -> request.startsWith("POST")));
    }

    private void runIndependentInquiry() {
        assertEquals(1, queued.size());
        when(execution.channel(anyString(), eq(7L), eq("Explain report 42"), any())).thenAnswer(call -> {
            call.getArgument(3, Runnable.class).run();
            return "independent answer";
        });
        queued.remove().run();
        verify(execution).channel(anyString(), eq(7L), eq("Explain report 42"), notNull());
        verifyNoMoreInteractions(execution);
    }

    @ParameterizedTest
    @ValueSource(strings = {"telegram", "discord"})
    void unboundAndDownstreamFailuresAreSilentWithDistinctSafeCodes(String channel) throws Exception {
        boolean isTelegram = channel.equals("telegram");
        var binding = bind(channel, isTelegram ? "999" : "111:999");
        var logger = (Logger) LoggerFactory.getLogger(ChannelMessageRouter.class);
        var logs = new ListAppender<ILoggingEvent>();
        logs.start();
        logger.addAppender(logs);
        try {
            when(execution.channel(anyString(), eq(7L), eq("hello"), any()))
                    .thenThrow(new BusinessException(503, "PROVIDER_FAILED", "CHANNEL_NOT_AUTHORIZED secret"))
                    .thenThrow(new IllegalStateException("secret-provider-error"));
            for (int attempt = 0; attempt < 3; attempt++) {
                if (isTelegram) {
                    telegram.activate("token", client(TELEGRAM_UPDATE), workers).poll();
                    queued.remove().run();
                } else {
                    discordMessage(DIRECT);
                }
                if (attempt == 0) {
                    verifyNoInteractions(execution, audit);
                    binding.setExternalId(isTelegram ? "123" : "111:222");
                }
            }
            verify(execution, times(2)).channel(anyString(), eq(7L), eq("hello"), notNull());
            assertEquals(isTelegram ? 3 : 9, requests.size());
            assertTrue(requests.stream().noneMatch(request -> request.startsWith("POST")));
            assertEquals(List.of("CHANNEL_NOT_AUTHORIZED", "CHANNEL_UNAVAILABLE", "CHANNEL_UNAVAILABLE"),
                    logs.list.stream().map(ILoggingEvent::getFormattedMessage).toList());
            logs.list.forEach(event -> assertNull(event.getThrowableProxy()));
        } finally {
            logger.detachAppender(logs);
            logs.stop();
        }
    }

    @Test
    void telegramRequiresPrivateSenderAndRechecksTheSameChatAfterRouting() throws Exception {
        String invalid = """
                {"ok":true,"result":[
                 {"update_id":1,"message":{"chat":{"id":123,"type":"group"},"from":{"id":123,"is_bot":false},"text":"hi"}},
                 {"update_id":2,"message":{"chat":{"id":123,"type":"private"},"from":{"id":999,"is_bot":false},"text":"hi"}},
                 {"update_id":3,"message":{"chat":{"id":123,"type":"private"},"from":{"id":123,"is_bot":true},"text":"hi"}},
                 {"update_id":4,"message":{"chat":{"id":999,"type":"private"},"from":{"id":999,"is_bot":false},"text":"hi"}}
                ]}""";
        var generation = telegram.activate("token", client(invalid, TELEGRAM_UPDATE, PRIVATE_CHAT, "{}"), workers);
        generation.poll();
        assertTrue(queued.isEmpty());
        when(router.routeMessage(eq("telegram"), eq("hello"), eq("123"), notNull())).thenReturn(() -> "reply");
        generation.poll();
        queued.remove().run();
        verify(router).routeMessage(eq("telegram"), eq("hello"), eq("123"), notNull());
        assertEquals(List.of("GET /getUpdates?offset=0&timeout=30", "GET /getUpdates?offset=5&timeout=30",
                "GET /getChat?chat_id=123", "POST /sendMessage"), requests);
    }

    @Test
    void telegramRejectsChangedAudienceAndRevokedDestination() throws Exception {
        when(router.routeMessage(eq("telegram"), eq("hello"), eq("123"), notNull())).thenReturn(() -> "private reply");
        for (String metadata : List.of("{\"ok\":true,\"result\":{\"id\":999,\"type\":\"private\"}}",
                "{\"ok\":true,\"result\":{\"id\":123,\"type\":\"group\"}}", "{}")) {
            telegram.activate("token", client(TELEGRAM_UPDATE, metadata), workers).poll();
            queued.remove().run();
        }
        telegram.activate("token", client(TELEGRAM_UPDATE), workers).poll();
        when(router.routeMessage(eq("telegram"), eq("hello"), eq("123"), notNull())).thenAnswer(call -> {
            when(router.getConfigValue("ai.channel.telegram.allowed-chat-ids")).thenReturn("");
            return (BoundChannelChatService.Reply) () -> "private reply";
        });
        queued.remove().run();
        verify(router, times(4)).routeMessage(eq("telegram"), eq("hello"), eq("123"), notNull());
        assertEquals(7, requests.size());
        assertTrue(requests.stream().noneMatch(r -> r.startsWith("POST")));
    }

    @Test
    void stoppedTelegramWorkCannotBorrowAReplacementClientEvenWithTheSameToken() throws Exception {
        var first = telegram.activate("token", client(TELEGRAM_UPDATE), workers);
        first.poll();
        var next = telegram.activate("token", client(TELEGRAM_UPDATE), workers);
        queued.remove().run();
        first.poll();
        verify(router, never()).routeMessage(any(), any(), any(), any());
        when(router.routeMessage(eq("telegram"), eq("hello"), eq("123"), notNull())).thenAnswer(call -> {
            telegram.stop();
            telegram.activate("token", client(), workers);
            return (BoundChannelChatService.Reply) () -> "old reply";
        });
        next.poll();
        queued.remove().run();
        verify(router).routeMessage(eq("telegram"), eq("hello"), eq("123"), notNull());
        assertTrue(telegram.isRunning());
        assertEquals(2, requests.size());
    }

    @Test
    void telegramRestartDuringFinalAudienceLookupSuppressesThePendingReply() throws Exception {
        when(router.routeMessage(eq("telegram"), eq("hello"), eq("123"), notNull())).thenReturn(() -> "old reply");
        WebClient original = client(TELEGRAM_UPDATE, PRIVATE_CHAT).mutate().filter((request, next) ->
                next.exchange(request).doOnNext(response -> {
                    if (request.url().getPath().equals("/getChat")) telegram.activate("token", client(), workers);
                })).build();
        telegram.activate("token", original, workers).poll();
        queued.remove().run();
        verify(router).routeMessage(eq("telegram"), eq("hello"), eq("123"), notNull());
        assertTrue(telegram.isRunning());
        assertEquals(List.of("GET /getUpdates?offset=0&timeout=30", "GET /getChat?chat_id=123"), requests);
    }

    @Test
    void interruptedTelegramWorkerDropsResponseWithoutFallback() throws Exception {
        when(router.routeMessage(eq("telegram"), eq("hello"), eq("123"), notNull())).thenAnswer(call -> {
            Thread.currentThread().interrupt();
            return (BoundChannelChatService.Reply) () -> "late reply";
        });
        telegram.activate("token", client(TELEGRAM_UPDATE), workers).poll();
        try {
            queued.remove().run();
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
        assertEquals(1, requests.size());
    }

    @Test
    void routerDenialAndFailureNeverGenerateFallbackMessages() throws Exception {
        when(router.routeMessage(eq("telegram"), eq("hello"), eq("123"), notNull())).thenThrow(new IllegalStateException("provider error"));
        telegram.activate("token", client(TELEGRAM_UPDATE), workers).poll();
        queued.remove().run();
        when(router.routeMessage(eq("discord"), eq("hello"), eq("111:222"), notNull())).thenReturn(null);
        discordMessage(DIRECT);
        verify(router).routeMessage(eq("telegram"), eq("hello"), eq("123"), notNull());
        verify(router).routeMessage(eq("discord"), eq("hello"), eq("111:222"), notNull());
        assertEquals(4, requests.size());
        assertTrue(requests.stream().noneMatch(r -> r.startsWith("POST")));
    }

    @Test
    void discordRequiresOneMatchingRecipientBothBeforeAndAfterRouting() {
        for (String metadata : List.of("{\"id\":\"111\",\"type\":1}", DIRECT.replace("222", "555"),
                DIRECT.replace("111", "999"), DIRECT.replace(":1,", ":3,"),
                DIRECT.replace("]", ",{\"id\":\"555\"}]"), "invalid")) {
            discordMessage(metadata);
        }
        verify(router, never()).routeMessage(any(), any(), any(), any());
        when(router.routeMessage(eq("discord"), eq("hello"), eq("111:222"), notNull())).thenReturn(() -> "private reply");
        discordMessage(DIRECT, DIRECT.replace("222", "555"));
        discordMessage(DIRECT, DIRECT.replace(":1,", ":3,"));
        verify(router, times(2)).routeMessage(eq("discord"), eq("hello"), eq("111:222"), notNull());
        assertTrue(requests.stream().noneMatch(r -> r.startsWith("POST")));
    }

    @Test
    void discordDoesNotDeliverWhenReplacedOrDisabledDuringRouting() {
        when(router.routeMessage(eq("discord"), eq("hello"), eq("111:222"), notNull())).thenAnswer(call -> {
            discord.activate("token", client(), workers);
            return (BoundChannelChatService.Reply) () -> "old reply";
        }).thenAnswer(call -> {
            when(router.getConfigValue("ai.channel.discord.enabled")).thenReturn("false");
            return (BoundChannelChatService.Reply) () -> "disabled reply";
        });
        discordMessage(DIRECT);
        discordMessage(DIRECT);
        verify(router, times(2)).routeMessage(eq("discord"), eq("hello"), eq("111:222"), notNull());
        assertEquals(6, requests.size());
    }

    @Test
    void discordChecksLiveAllowlistAndCredentialsEvenWithoutRestart() {
        when(router.routeMessage(eq("discord"), eq("hello"), eq("111:222"), notNull())).thenAnswer(call -> {
            when(router.getConfigValue("ai.channel.discord.allowed-channel-ids")).thenReturn("333");
            return (BoundChannelChatService.Reply) () -> "revoked reply";
        }).thenAnswer(call -> {
            when(router.decryptConfig("ai.channel.discord.bot-token")).thenReturn("replacement");
            return (BoundChannelChatService.Reply) () -> "old reply";
        });
        discordMessage(DIRECT);
        when(router.getConfigValue("ai.channel.discord.allowed-channel-ids")).thenReturn("111");
        discordMessage(DIRECT);
        verify(router, times(2)).routeMessage(eq("discord"), eq("hello"), eq("111:222"), notNull());
        assertEquals(6, requests.size());
    }

    @Test
    void discordSeparatesCursorsAndRejectsMessagesFromAnUnexpectedChannel() {
        var generation = discord.activate("token", client(
                "[{\"channel_id\":\"111\",\"id\":\"9\"}]", "[{\"channel_id\":\"333\",\"id\":\"12345\"}]",
                DISCORD_MESSAGES, DISCORD_MESSAGES.replace("10", "12346"), DISCORD_MESSAGES, "[]"), workers);
        for (int i = 0; i < 3; i++) {
            generation.poll("111");
            generation.poll("333");
        }
        assertEquals(1, queued.size());
        assertEquals(List.of("GET /channels/111/messages?limit=1", "GET /channels/333/messages?limit=1",
                "GET /channels/111/messages?after=9&limit=50", "GET /channels/333/messages?after=12345&limit=50",
                "GET /channels/111/messages?after=10&limit=50", "GET /channels/333/messages?after=12345&limit=50"), requests);
        discord.stop();
        queued.remove().run();
        verify(router, never()).routeMessage(any(), any(), any(), any());
        assertEquals(6, requests.size());
    }

    private void discordMessage(String... metadata) {
        List<String> responses = new ArrayList<>(List.of("[]", DISCORD_MESSAGES));
        responses.addAll(List.of(metadata));
        var generation = discord.activate("token", client(responses.toArray(String[]::new)), workers);
        generation.poll("111");
        generation.poll("111");
        queued.remove().run();
    }

    private WebClient client(String... bodies) {
        Queue<String> responses = new ArrayDeque<>(List.of(bodies));
        return WebClient.builder().exchangeFunction(request -> {
            requests.add(request.method() + " " + request.url());
            return Mono.just(ClientResponse.create(HttpStatus.OK).body(responses.remove()).build());
        }).build();
    }
}
