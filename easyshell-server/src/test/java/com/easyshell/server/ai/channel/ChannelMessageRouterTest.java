package com.easyshell.server.ai.channel;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.easyshell.server.model.entity.SystemConfig;
import com.easyshell.server.repository.SystemConfigRepository;
import com.easyshell.server.util.CryptoUtils;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Optional;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ChannelMessageRouterTest {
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
