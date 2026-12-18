package com.easyshell.server.ai.channel;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.easyshell.server.model.entity.SystemConfig;
import com.easyshell.server.repository.SystemConfigRepository;
import com.easyshell.server.util.CryptoUtils;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ChannelMessageRouterTest {
    static final class Channels {
        private final Map<String, SystemConfig> rows = new TreeMap<>();
        final List<BotChannelService> services = new ArrayList<>();
        final ChannelMessageRouter router;

        Channels() {
            var configs = mock(SystemConfigRepository.class);
            when(configs.findByConfigKey(anyString())).thenAnswer(call -> Optional.ofNullable(rows.get(call.getArgument(0))));
            when(configs.findByConfigKeyStartingWithOrderByConfigKey(anyString())).thenAnswer(call -> rows.values()
                    .stream().filter(row -> row.getConfigKey().startsWith(call.getArgument(0, String.class))).toList());
            var crypto = mock(CryptoUtils.class);
            when(crypto.decrypt(anyString())).thenAnswer(call -> call.getArgument(0));
            router = new ChannelMessageRouter(services, configs, crypto);
        }

        void set(String channel, String name, String value) {
            String key = "ai.channel." + channel + "." + name;
            var row = rows.computeIfAbsent(key, ignored -> new SystemConfig());
            row.setConfigKey(key);
            row.setConfigValue(value);
        }
    }

    private final Channels channels = new Channels();
    private final ChannelMessageRouter router = channels.router;
    private final ObjectMapper json = new ObjectMapper();
    private final List<String> requests = new ArrayList<>();
    private Runnable afterRequest = () -> {};
    private final WebClient client = WebClient.builder().exchangeFunction(request -> {
        String path = request.url().getPath();
        requests.add(path);
        afterRequest.run();
        String response = path.endsWith("accessToken") ? "{\"accessToken\":\"fake\",\"expireIn\":7200}"
                : "{\"processQueryKey\":\"ack\",\"errcode\":0}";
        return Mono.just(ClientResponse.create(HttpStatus.OK).body(response).build());
    }).build();

    private void startApp(String channel, String targets) {
        boolean ding = "dingtalk".equals(channel);
        channels.set(channel, "enabled", "true");
        channels.set(channel, "mode", "stream");
        channels.set(channel, ding ? "client-id" : "app-id", "id");
        channels.set(channel, ding ? "client-secret" : "app-secret", "secret");
        channels.set(channel, "secret", "signing-key");
        channels.set(channel, "webhook-url", "https://example.invalid/hook");
        channels.set(channel, "push-targets", targets);
        channels.services.add(ding ? new DingtalkBotService(router, json, client) : new FeishuBotService(router, json, client));
        router.init();
    }

    @ParameterizedTest
    @ValueSource(strings = {"push-targets", "client-secret", "mode", "webhook-url", "enabled"})
    void configurationDriftWithoutRefreshCannotApproveOrSendAnOldTransport(String setting) {
        startApp("dingtalk", "user:first");
        var revision = router.destinationRevision("dingtalk");
        assertNotNull(revision);
        assertFalse(revision.contains("first"));
        channels.set("dingtalk", setting, "user:other");
        assertNull(router.destinationRevision("dingtalk"));
        assertEquals(PushOutcome.INVALID_TARGET, router.pushMessageDetailed("dingtalk", "text", revision).outcome());
        assertTrue(requests.isEmpty());
    }

    @Test void sameSettingsRefreshWhileAwaitingApprovalRequiresANewReview() {
        startApp("dingtalk", "webhook");
        var revision = router.destinationRevision("dingtalk");
        assertNotNull(revision);
        router.refreshChannel("dingtalk");
        var current = router.destinationRevision("dingtalk");
        assertNotNull(current);
        assertNotEquals(revision, current);
        assertEquals(PushOutcome.INVALID_TARGET, router.pushMessageDetailed("dingtalk", "text", revision).outcome());
        assertEquals(PushOutcome.INVALID_TARGET, router.pushMessageDetailed("dingtalk", "text", null).outcome());
        assertTrue(requests.isEmpty());
        assertEquals(PushOutcome.DELIVERED, router.pushMessageDetailed("dingtalk", "text", current).outcome());
        assertEquals(List.of("/hook"), requests);
    }

    @Test void recipientChangeDuringTokenAcquisitionWithholdsTheMessage() {
        startApp("dingtalk", "user:first");
        var revision = router.destinationRevision("dingtalk");
        afterRequest = () -> channels.set("dingtalk", "push-targets", "user:other");
        var receipt = router.pushMessageDetailed("dingtalk", "text", revision);
        assertEquals(PushOutcome.CHANNEL_NOT_RUNNING, receipt.outcome());
        assertEquals(List.of("/v1.0/oauth2/accessToken"), requests);
    }

    @Test void noReadTransactionOrGenerationMonitorSpansTokenOrMessageExchange() {
        var manager = mock(PlatformTransactionManager.class);
        var reading = new AtomicBoolean();
        when(manager.getTransaction(any())).thenAnswer(call -> {
            assertFalse(reading.getAndSet(true));
            return new SimpleTransactionStatus();
        });
        doAnswer(call -> {
            assertTrue(reading.getAndSet(false));
            return null;
        }).when(manager).commit(any());
        router.configureSettingsReads(manager);
        startApp("dingtalk", "user:first");
        var bot = channels.services.get(0);
        var revision = router.destinationRevision("dingtalk");
        afterRequest = () -> {
            assertFalse(reading.get());
            assertFalse(Thread.holdsLock(bot));
            assertFalse(Thread.holdsLock(bot.activeTransport()));
        };
        assertEquals(PushOutcome.DELIVERED, router.pushMessageDetailed("dingtalk", "text", revision).outcome());
        assertEquals(2, requests.size());
        verify(manager, atLeastOnce()).commit(any());
    }

    @Test void refreshBetweenRecipientsCannotBorrowTheReplacementWebhook() {
        startApp("dingtalk", "user:first,webhook");
        var revision = router.destinationRevision("dingtalk");
        afterRequest = () -> {
            if (requests.size() == 2) {
                channels.set("dingtalk", "webhook-url", "https://example.invalid/replacement");
                router.refreshChannel("dingtalk");
            }
        };
        var receipt = router.pushMessageDetailed("dingtalk", "text", revision);
        assertTrue(receipt.partial());
        assertEquals(Map.of("target-1", PushOutcome.DELIVERED, "target-2", PushOutcome.CHANNEL_NOT_RUNNING), receipt.targets());
        assertEquals(List.of("/v1.0/oauth2/accessToken", "/v1.0/robot/oToMessages/batchSend"), requests);
    }

    @Test void exactTextLimitsUseAdapterCharacterAndUtf8Bounds() {
        for (String channel : List.of("telegram", "discord", "wechat-work", "slack")) {
            channels.set(channel, "enabled", "true");
            channels.set(channel, "bot-token", "token");
            channels.set(channel, "webhook-url", "https://example.invalid/hook");
        }
        channels.set("telegram", "allowed-chat-ids", "-123");
        channels.set("discord", "allowed-channel-ids", "111");
        var telegram = new TelegramBotService(router, json);
        var discord = new DiscordBotService(router);
        telegram.activate("token", client, mock(ExecutorService.class));
        discord.activate("token", client, mock(ExecutorService.class));
        channels.services.addAll(List.of(telegram, discord, new WeComBotService(router, json), new SlackBotService(router)));
        router.init();
        assertBoundary("telegram", "a".repeat(4096));
        assertBoundary("discord", "😀".repeat(1000));
        assertBoundary("wechat-work", "😀".repeat(512));
        assertBoundary("slack", "a".repeat(40_000));
        assertFalse(router.canDeliverExactly("telegram", "text\ud800"));
        assertFalse(router.canDeliverExactly("telegram", " "));
        assertTrue(requests.isEmpty());
    }

    @Test void exactStreamLimitCountsEscapedDingTalkParameterBeforeAnyTarget() throws Exception {
        startApp("dingtalk", "webhook,group:cid");
        int available = 15_000 - json.writeValueAsBytes(Map.of("content", "")).length;
        assertBoundary("dingtalk", escaped(available));
        assertTrue(requests.isEmpty());
    }

    @Test void exactFeishuLimitIncludesSignatureEnvelopeAndNestedApiEncoding() throws Exception {
        startApp("feishu", "user:ou_1,webhook");
        int available = 20_000 - json.writeValueAsBytes(Map.of("msg_type", "text", "timestamp", "0".repeat(10),
                "sign", "s".repeat(44), "content", Map.of("text", ""))).length;
        assertBoundary("feishu", escaped(available));
        channels.set("feishu", "push-targets", "user:ou_1");
        router.refreshChannel("feishu");
        int apiBytes = 150_000 - json.writeValueAsBytes(Map.of("receive_id", "ou_1", "msg_type", "text",
                "content", json.writeValueAsString(Map.of("text", "")))).length;
        assertBoundary("feishu", "\"".repeat(apiBytes / 4) + "a".repeat(apiBytes % 4));
        assertTrue(requests.isEmpty());
    }

    private String escaped(int bytes) {
        return "\u0001".repeat(bytes / 6) + "a".repeat(bytes % 6);
    }

    private void assertBoundary(String channel, String text) {
        assertTrue(router.canDeliverExactly(channel, text), channel);
        assertFalse(router.canDeliverExactly(channel, text + "x"), channel);
        var revision = router.destinationRevision(channel);
        assertEquals(PushOutcome.INVALID_MESSAGE, router.pushMessageDetailed(channel, text + "x", revision).outcome());
    }

    @Test void receiptPreservesEachTargetAndDoesNotExposeDestinationSecrets() {
        var channel=mock(BotChannelService.class);
        when(channel.getChannelKey()).thenReturn("telegram");
        when(channel.isRunning()).thenReturn(true);
        when(channel.pushMessageWithOutcome("accepted-secret", "notification")).thenReturn(PushOutcome.DELIVERED);
        when(channel.pushMessageWithOutcome("timeout-secret", "notification")).thenThrow(new IllegalStateException("secret-response"));
        when(channel.pushMessageWithOutcome("rejected-secret", "notification")).thenReturn(PushOutcome.PUSH_FAILED);
        var configs=mock(SystemConfigRepository.class);
        var enabled=mock(SystemConfig.class);when(enabled.getConfigValue()).thenReturn("true");
        var targets=mock(SystemConfig.class);when(targets.getConfigValue()).thenReturn("accepted-secret,timeout-secret,rejected-secret,accepted-secret");
        when(configs.findByConfigKey("ai.channel.telegram.enabled")).thenReturn(Optional.of(enabled));
        when(configs.findByConfigKey("ai.channel.telegram.allowed-chat-ids")).thenReturn(Optional.of(targets));
        var router=new ChannelMessageRouter(List.of(channel),configs,mock(CryptoUtils.class));router.init();
        Logger logger = (Logger) LoggerFactory.getLogger(ChannelMessageRouter.class);
        Level previousLevel = logger.getLevel();
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            // A preceding Spring context may have set the inherited threshold to WARN.
            logger.setLevel(Level.INFO);
            var receipt = router.pushMessageDetailed("telegram", "notification");
            assertEquals(PushOutcome.DELIVERED, receipt.outcome()); // legacy aggregate retained
            assertTrue(receipt.partial());
            assertEquals(java.util.Map.of("target-1", PushOutcome.DELIVERED, "target-2", PushOutcome.UNKNOWN,
                    "target-3", PushOutcome.PUSH_FAILED), receipt.targets());
            assertFalse(receipt.toString().contains("secret"));
            assertEquals(3, appender.list.size());
            assertEquals(List.of(Level.INFO, Level.WARN, Level.WARN),
                    appender.list.stream().map(ILoggingEvent::getLevel).toList());
            for (ILoggingEvent event : appender.list) {
                assertFalse(event.getFormattedMessage().contains("secret"));
                assertNull(event.getThrowableProxy());
            }
            verify(channel).pushMessageWithOutcome("accepted-secret", "notification");
            verify(channel).pushMessageWithOutcome("timeout-secret", "notification");
        } finally {
            logger.setLevel(previousLevel);
            logger.detachAppender(appender);
            appender.stop();
        }
    }

    @Test void timeoutAfterRemoteAcceptanceIsUnknownNeverFailedAndNeverRetried() {
        var channel=mock(BotChannelService.class);when(channel.getChannelKey()).thenReturn("wechat-work");when(channel.isRunning()).thenReturn(true);
        var accepted=new java.util.concurrent.atomic.AtomicInteger();
        when(channel.pushMessageWithOutcome("webhook","notification")).thenAnswer(call->{accepted.incrementAndGet();throw new java.net.SocketTimeoutException("ack lost");});
        var configs=mock(SystemConfigRepository.class);var enabled=mock(SystemConfig.class);when(enabled.getConfigValue()).thenReturn("true");
        when(configs.findByConfigKey("ai.channel.wechat-work.enabled")).thenReturn(Optional.of(enabled));
        var router=new ChannelMessageRouter(List.of(channel),configs,mock(CryptoUtils.class));router.init();
        var receipt=router.pushMessageDetailed("wechat-work","notification");
        assertEquals(PushOutcome.UNKNOWN,receipt.outcome());assertEquals(PushOutcome.UNKNOWN,receipt.targets().get("target-1"));assertEquals(1,accepted.get());
    }

    @Test void unregisteredStoppedAndUnconfiguredChannelsAreProvablyNotSent() {
        var channel=mock(BotChannelService.class);when(channel.getChannelKey()).thenReturn("telegram");
        var configs=mock(SystemConfigRepository.class);var enabled=mock(SystemConfig.class);when(enabled.getConfigValue()).thenReturn("true");
        when(configs.findByConfigKey("ai.channel.telegram.enabled")).thenReturn(Optional.of(enabled));
        var router=new ChannelMessageRouter(List.of(channel),configs,mock(CryptoUtils.class));router.init();
        assertEquals(PushOutcome.CHANNEL_UNKNOWN,router.pushMessageDetailed("missing","notification").outcome());
        assertEquals(PushOutcome.CHANNEL_NOT_RUNNING,router.pushMessageDetailed("telegram","notification").outcome());
        when(channel.isRunning()).thenReturn(true);
        var receipt=router.pushMessageDetailed("telegram","notification");assertEquals(PushOutcome.NO_TARGETS,receipt.outcome());assertTrue(receipt.targets().isEmpty());
        verify(channel,never()).pushMessageWithOutcome(anyString(),anyString());
    }
    @Test
    void explicitlyBoundInboundDelegatesWithoutReturningInternalErrors() {
        var bound=mock(BoundChannelChatService.class);
        var router=new ChannelMessageRouter(List.of(),mock(SystemConfigRepository.class),mock(CryptoUtils.class));
        org.springframework.test.util.ReflectionTestUtils.setField(router,"boundChat",bound);
        BooleanSupplier guard = () -> true;
        when(bound.reply("telegram", "12345", "hello", guard)).thenReturn(() -> "reply");
        assertEquals("reply", router.routeMessage("telegram", "hello", "12345", guard).authorizedText());
        when(bound.reply("telegram", "12345", "hello", guard)).thenThrow(new IllegalStateException("secret-provider-error"));
        assertNull(router.routeMessage("telegram", "hello", "12345", guard));
        assertNull(router.routeMessage("telegram", "hello", "12345", null));
        verify(bound, times(2)).reply("telegram", "12345", "hello", guard);
        verifyNoMoreInteractions(bound);
    }

    @Test
    void inboundAlwaysFailsClosedWithoutReadingConfigurationOrLoggingUntrustedData() {
        SystemConfigRepository configs = mock(SystemConfigRepository.class);
        ChannelMessageRouter router = new ChannelMessageRouter(List.of(), configs, mock(CryptoUtils.class));
        Logger logger = (Logger) LoggerFactory.getLogger(ChannelMessageRouter.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            for (String message : new String[]{"secret-message", "/new", null}) {
                var result = router.routeMessage("secret-channel", message, "secret-identity", () -> true);
                assertNull(result);
            }
            verifyNoInteractions(configs);
            assertEquals(3, appender.list.size());
            for (ILoggingEvent event : appender.list) {
                assertEquals(Level.WARN, event.getLevel());
                assertFalse(event.getFormattedMessage().contains("secret"));
                assertNull(event.getThrowableProxy());
            }
        } finally {
            logger.detachAppender(appender);
            appender.stop();
        }
    }

    @Test
    void outboundPushRemainsAvailable() {
        BotChannelService channel = mock(BotChannelService.class);
        when(channel.getChannelKey()).thenReturn("wechat-work");
        when(channel.isRunning()).thenReturn(true);
        when(channel.pushMessageWithOutcome("webhook", "notification")).thenReturn(PushOutcome.DELIVERED);
        SystemConfigRepository configs = mock(SystemConfigRepository.class);
        SystemConfig enabled = mock(SystemConfig.class);
        when(enabled.getConfigValue()).thenReturn("true");
        when(configs.findByConfigKey("ai.channel.wechat-work.enabled")).thenReturn(Optional.of(enabled));
        ChannelMessageRouter router = new ChannelMessageRouter(List.of(channel), configs, mock(CryptoUtils.class));
        router.init();
        assertEquals(PushOutcome.DELIVERED, router.pushMessage(" WeCom ", "notification"));
        verify(channel).pushMessageWithOutcome("webhook", "notification");
    }

    @Test
    void routesUsingTheActiveAdapterModeAndDeduplicatesStreamTargets() {
        var channel = mock(BotChannelService.class);
        when(channel.getChannelKey()).thenReturn("dingtalk");
        when(channel.isRunning()).thenReturn(true);
        when(channel.isStreamMode()).thenReturn(true, false);
        when(channel.pushMessageWithOutcome(anyString(), eq("notification"))).thenReturn(PushOutcome.DELIVERED);
        var configs = mock(SystemConfigRepository.class);
        var targets = mock(SystemConfig.class);
        when(targets.getConfigValue()).thenReturn("group:CID-test, GROUP : CID-test");
        when(configs.findByConfigKey("ai.channel.dingtalk.push-targets")).thenReturn(Optional.of(targets));
        var router = new ChannelMessageRouter(List.of(channel), configs, mock(CryptoUtils.class));
        router.init();

        assertEquals(1, router.pushMessageDetailed("dingtalk", "notification").targets().size());
        assertEquals(1, router.pushMessageDetailed("dingtalk", "notification").targets().size());
        var sends = inOrder(channel);
        sends.verify(channel).pushMessageWithOutcome("group:CID-test", "notification");
        sends.verify(channel).pushMessageWithOutcome("webhook", "notification");
        verify(configs, times(1)).findByConfigKey("ai.channel.dingtalk.push-targets");
    }
}
