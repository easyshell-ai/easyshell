package com.easyshell.server.ai.channel;

import com.easyshell.server.model.entity.SystemConfig;
import com.easyshell.server.repository.SystemConfigRepository;
import com.easyshell.server.util.CryptoUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Lazy;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionOperations;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiFunction;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.stream.Collectors;

@Slf4j
@Service
public class ChannelMessageRouter {

    private final List<BotChannelService> channelServices;
    private final SystemConfigRepository systemConfigRepository;
    private final CryptoUtils cryptoUtils;

    private final Map<String, BotChannelService> serviceMap = new ConcurrentHashMap<>();
    @Autowired
    private BoundChannelChatService boundChat;
    private TransactionOperations settingsReads = TransactionOperations.withoutTransaction();

    @Autowired
    void configureSettingsReads(PlatformTransactionManager manager) {
        // Neither an after-commit callback nor a pending delivery may reuse managed configuration rows.
        var read = new TransactionTemplate(manager);
        read.setReadOnly(true);
        read.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        settingsReads = read;
    }

    public ChannelMessageRouter(@Lazy List<BotChannelService> channelServices,
                                 SystemConfigRepository systemConfigRepository,
                                 CryptoUtils cryptoUtils) {
        this.channelServices = channelServices;
        this.systemConfigRepository = systemConfigRepository;
        this.cryptoUtils = cryptoUtils;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void init() {
        serviceMap.putAll(channelServices.stream()
                .collect(Collectors.toMap(BotChannelService::getChannelKey, Function.identity())));
        startEnabledChannels();
    }

    @PreDestroy
    public void shutdown() {
        serviceMap.values().forEach(svc -> {
            try {
                if (svc.isRunning()) {
                    svc.stop();
                    log.info("Stopped channel: {}", svc.getChannelKey());
                }
            } catch (Exception e) {
                log.warn("CHANNEL_STOP_FAILED channel={} type={}", svc.getChannelKey(), e.getClass().getSimpleName());
            }
        });
    }

    public void startEnabledChannels() {
        serviceMap.forEach((key, svc) -> {
            boolean enabled = "true".equals(getConfigValue("ai.channel." + key + ".enabled"));
            if (enabled && !svc.isRunning()) {
                try {
                    svc.start();
                    log.info("Started channel: {}", key);
                } catch (Exception e) {
                    log.error("CHANNEL_START_FAILED channel={} type={}", key, e.getClass().getSimpleName());
                }
            } else if (!enabled && svc.isRunning()) {
                try {
                    svc.stop();
                    log.info("Stopped channel (disabled): {}", key);
                } catch (Exception e) {
                    log.warn("CHANNEL_STOP_FAILED channel={} type={}", key, e.getClass().getSimpleName());
                }
            }
        });
    }

    public void refreshChannel(String channelKey) {
        BotChannelService svc = serviceMap.get(channelKey);
        if (svc == null) return;
        boolean enabled = "true".equals(getConfigValue("ai.channel." + channelKey + ".enabled"));
        if (enabled) {
            if (svc.isRunning()) svc.stop();
            svc.start();
            log.info("Refreshed channel: {}", channelKey);
        } else if (svc.isRunning()) {
            svc.stop();
            log.info("Stopped channel (disabled): {}", channelKey);
        }
    }

    /**
     * Explicit deployment bindings only. Never use a shared account or let external
     * session commands select local session IDs; unbound identities remain denied.
     */
    public BoundChannelChatService.Reply routeMessage(String channelKey, String userMessage, String externalUserId,
                                                     BooleanSupplier destinationAuthorized) {
        if (boundChat != null && destinationAuthorized != null) {
            try {
                return boundChat.reply(channelKey, externalUserId, userMessage, destinationAuthorized);
            } catch (com.easyshell.server.common.exception.BusinessException rejected) {
                if (!"CHANNEL_NOT_AUTHORIZED".equals(rejected.getErrorCode())) return unavailable();
            } catch (RuntimeException failed) {
                return unavailable();
            }
        }
        // Do not log caller-controlled identifiers, message contents, or credentials.
        log.warn("CHANNEL_NOT_AUTHORIZED");
        return null;
    }

    private static BoundChannelChatService.Reply unavailable() {
        log.warn("CHANNEL_UNAVAILABLE");
        return null;
    }

    public String getConfigValue(String key) {
        return systemConfigRepository.findByConfigKey(key)
                .map(SystemConfig::getConfigValue)
                .orElse(null);
    }

    public String decryptConfig(String key) {
        return decrypt(getConfigValue(key));
    }

    private String decrypt(String encrypted) {
        if (encrypted == null || encrypted.isBlank()) return null;
        try {
            return cryptoUtils.decrypt(encrypted);
        } catch (Exception e) {
            log.warn("CHANNEL_CONFIGURATION_UNAVAILABLE type={}", e.getClass().getSimpleName());
            return null;
        }
    }

    /**
     * Push a message to the destinations configured for the specified channel.
     *
     * <p>Unregistered or disabled channels and channels with no resolvable targets log
     * a warning without throwing. Check {@link PushOutcome}; only {@code DELIVERED}
     * confirms delivery.</p>
     *
     * @param channelKey channel identifier (telegram, discord, dingtalk, slack, feishu, or wechat-work)
     * @param content message body
     * @return outcome; {@link PushOutcome#DELIVERED} means at least one target confirmed receipt
     */
    public PushOutcome pushMessage(String channelKey, String content) {
        return pushMessageDetailed(channelKey,content).outcome();
    }

    public record PushReceipt(PushOutcome outcome, Map<String, PushOutcome> targets) {
        public boolean consistent() {
            if (outcome == null || targets == null) return false;
            if (targets.isEmpty()) return !outcome.attempted() || outcome == PushOutcome.UNKNOWN;
            return targets.values().stream().noneMatch(java.util.Objects::isNull) && outcome == aggregate(targets);
        }

        public boolean partial() {
            return outcome == PushOutcome.DELIVERED
                    && targets.values().stream().anyMatch(target -> target != PushOutcome.DELIVERED);
        }
    }

    public static String normalizeChannelKey(String channelKey) {
        String normalized = channelKey == null ? "" : channelKey.strip().toLowerCase(Locale.ROOT);
        return "wecom".equals(normalized) ? "wechat-work" : normalized;
    }

    public PushReceipt pushMessageDetailed(String channelKey, String content) {
        String channel = normalizeChannelKey(channelKey);
        BotChannelService svc = serviceMap.get(channel);
        if (svc == null) {
            log.warn("Cannot push message: channel is not registered");
            return new PushReceipt(PushOutcome.CHANNEL_UNKNOWN, Map.of());
        }
        if (!svc.isRunning()) {
            log.warn("Cannot push message: channel '{}' not running (enabled=false or failed to start)", channel);
            return new PushReceipt(PushOutcome.CHANNEL_NOT_RUNNING, Map.of());
        }
        var targets = resolvePushTargets(channel, svc.isStreamMode(), this::getConfigValue);
        return dispatch(channel, content, targets, svc::pushMessageWithOutcome);
    }

    public Map<String, Boolean> enabledChannels() {
        var keys = NotificationDeliveries.CHANNELS.stream().collect(Collectors.toMap(Function.identity(),
                channel -> "ai.channel." + channel + ".enabled"));
        var values = systemConfigRepository.valuesFor(java.util.Set.copyOf(keys.values()));
        var result = new LinkedHashMap<String, Boolean>();
        NotificationDeliveries.CHANNELS.forEach(channel -> result.put(channel, "true".equals(values.get(keys.get(channel)))));
        return result;
    }

    /** Credentials, mode and recipients for one activation come from the same query. */
    final class Settings {
        private record Value(Long id, LocalDateTime updated, String stored) {}
        private final String prefix;
        private final Map<String, Value> values;
        final List<String> targets;

        private Settings(String channel) {
            prefix = "ai.channel." + channel + ".";
            values = read();
            targets = resolvePushTargets(channel, streamMode(), this::value);
        }

        private Map<String, Value> read() {
            return settingsReads.execute(tx -> systemConfigRepository.findByConfigKeyStartingWithOrderByConfigKey(prefix)
                    .stream().collect(Collectors.toUnmodifiableMap(SystemConfig::getConfigKey,
                            row -> new Value(row.getId(), row.getUpdatedAt(), row.getConfigValue()))));
        }

        private String value(String key) {
            var setting = values.get(key);
            return setting == null ? null : setting.stored();
        }

        String secret(String name) {
            return decrypt(value(prefix + name));
        }

        boolean streamMode() {
            return "stream".equalsIgnoreCase(value(prefix + "mode"));
        }

        boolean isCurrent() {
            return "true".equals(value(prefix + "enabled")) && values.equals(read());
        }
    }

    Settings settings(String channel) {
        return new Settings(channel);
    }

    private BotChannelService.Transport destination(String channel) {
        if (channel == null || !NotificationDeliveries.CHANNELS.contains(channel)) return null;
        var service = serviceMap.get(channel);
        var transport = service == null ? null : service.activeTransport();
        if (transport == null || transport.settings.targets.isEmpty()
                || !transport.settings.targets.stream().allMatch(transport::accepts)) return null;
        return transport.reviewable() ? transport : null;
    }

    public String destinationRevision(String channel) {
        var transport = destination(channel);
        return transport == null ? null : transport.revision;
    }

    public boolean canDeliverExactly(String channel, String body) {
        var transport = destination(channel);
        return transport != null && fits(transport, body);
    }

    private static boolean fits(BotChannelService.Transport transport, String body) {
        return body != null && !body.isBlank() && StandardCharsets.UTF_8.newEncoder().canEncode(body)
                && transport.settings.targets.stream().allMatch(target -> transport.fits(target, body));
    }

    @Transactional(propagation = Propagation.NEVER)
    public PushReceipt pushMessageDetailed(String channelKey, String content, String reviewedRevision) {
        String channel = normalizeChannelKey(channelKey);
        var transport = destination(channel);
        if (transport == null || !transport.revision.equals(reviewedRevision)) {
            return new PushReceipt(PushOutcome.INVALID_TARGET, Map.of());
        }
        if (!fits(transport, content)) return new PushReceipt(PushOutcome.INVALID_MESSAGE, Map.of());
        return dispatch(channel, content, transport.settings.targets,
                (target, body) -> transport.send(target, body, transport.reviewedHttp));
    }

    private PushReceipt dispatch(String channel, String content, List<String> targets,
                                 BiFunction<String, String, PushOutcome> send) {
        if (targets.isEmpty()) {
            log.warn("No push targets resolved for channel '{}'", channel);
            return new PushReceipt(PushOutcome.NO_TARGETS, Map.of());
        }
        Map<String, PushOutcome> outcomes = new LinkedHashMap<>();
        int ordinal = 0;
        for (String target : targets) {
            String key = "target-" + (++ordinal);
            PushOutcome outcome;
            try {
                outcome = send.apply(target, content);
            } catch (Exception e) {
                // The exception can carry a target ID, webhook URL or provider response.
                outcome = PushOutcome.UNKNOWN;
            }
            if (outcome == null) outcome = PushOutcome.UNKNOWN;
            outcomes.put(key, outcome);
            if (outcome == PushOutcome.DELIVERED) {
                log.info("Push result: channel={}, target={}, outcome={}", channel, key, outcome.code());
            } else {
                log.warn("Push result: channel={}, target={}, outcome={}", channel, key, outcome.code());
            }
        }
        return new PushReceipt(aggregate(outcomes), Collections.unmodifiableMap(outcomes));
    }

    private static PushOutcome aggregate(Map<String, PushOutcome> outcomes) {
        if (outcomes.containsValue(PushOutcome.DELIVERED)) return PushOutcome.DELIVERED;
        if (outcomes.containsValue(PushOutcome.UNKNOWN)) return PushOutcome.UNKNOWN;
        if (outcomes.containsValue(PushOutcome.PUSH_FAILED)) return PushOutcome.PUSH_FAILED;
        PushOutcome first = outcomes.values().iterator().next();
        return outcomes.values().stream().allMatch(first::equals) ? first : PushOutcome.NO_TARGETS;
    }

    /**
     * Push a message to multiple channels asynchronously.
     * @param channelKeys channel identifiers
     * @param content message body
     */
    @Async
    public void pushToChannelsAsync(List<String> channelKeys, String content) {
        for (String channelKey : channelKeys.stream().map(ChannelMessageRouter::normalizeChannelKey).distinct().toList()) {
            pushMessage(channelKey, content);
        }
    }

    /**
     * Resolve push destinations from channel configuration.
     * Telegram uses allowed-chat-ids; Discord uses allowed-channel-ids.
     * Slack and WeCom use a single outbound webhook.
     * DingTalk and Feishu use a dedicated Stream destination or one configured outbound webhook.
     */
    private List<String> resolvePushTargets(String channelKey, boolean streamMode, Function<String, String> value) {
        return switch (channelKey) {
            case "telegram" -> {
                String chatIds = value.apply("ai.channel.telegram.allowed-chat-ids");
                yield parseCsvList(chatIds).stream().map(ChannelMessageRouter::normalizeTelegramTarget)
                        .distinct().toList();
            }
            case "discord" -> {
                String channelIds = value.apply("ai.channel.discord.allowed-channel-ids");
                yield parseCsvList(channelIds);
            }
            case "dingtalk", "feishu" -> streamMode
                    ? resolveStreamTargets(value.apply("ai.channel." + channelKey + ".push-targets")) : List.of("webhook");
            case "wechat-work", "slack" -> List.of("webhook");
            default -> List.of();
        };
    }

    private List<String> resolveStreamTargets(String targets) {
        if (targets == null || targets.isBlank()) return List.of("webhook");
        return parseCsvList(targets).stream().map(target -> {
            int separator = target.indexOf(':');
            if (separator < 0) return target.toLowerCase(Locale.ROOT);
            return target.substring(0, separator).strip().toLowerCase(Locale.ROOT) + ":"
                    + target.substring(separator + 1).strip();
        }).distinct().toList();
    }

    private static String normalizeTelegramTarget(String target) {
        if (target.startsWith("@")) return target.toLowerCase(Locale.ROOT);
        try {
            return Long.toString(Long.parseLong(target));
        } catch (NumberFormatException invalid) {
            return target;
        }
    }

    private List<String> parseCsvList(String csv) {
        if (csv == null || csv.isBlank()) return List.of();
        return Arrays.stream(csv.split(","))
                .map(String::strip)
                .filter(s -> !s.isEmpty())
                .distinct()
                .toList();
    }
}
