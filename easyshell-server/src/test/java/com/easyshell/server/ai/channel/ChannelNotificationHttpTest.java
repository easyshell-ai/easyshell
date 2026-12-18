package com.easyshell.server.ai.channel;

import com.easyshell.server.model.entity.SystemConfig;
import com.easyshell.server.repository.SystemConfigRepository;
import com.easyshell.server.util.CryptoUtils;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.reactive.function.client.ClientRequest;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.http.HttpStatus;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static com.easyshell.server.ai.channel.PushOutcome.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ChannelNotificationHttpTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String DING_TOKEN = """
            {"accessToken":"test-access-token","expireIn":7200}""";
    private static final String FEISHU_TOKEN = """
            {"code":0,"tenant_access_token":"test-tenant-token","expire":7200}""";

    private final Queue<Response> responses = new ConcurrentLinkedQueue<>();
    private final List<Request> requests = new CopyOnWriteArrayList<>();
    private final CountDownLatch releaseResponse = new CountDownLatch(1);
    private final ChannelMessageRouter config = mock(ChannelMessageRouter.class);
    private HttpServer server;
    private URI base;
    private WebClient client;

    @BeforeEach
    void startHttpServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", this::respond);
        server.start();
        base = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
        client = ChannelHttp.builder(Duration.ofSeconds(2)).baseUrl(base.toString())
                .filter((request, next) -> {
                    // Keep the adapter's real path, query, headers and body. Route only to loopback.
                    URI url = request.url();
                    String target = url.getRawPath();
                    if (url.getRawQuery() != null) target += "?" + url.getRawQuery();
                    return next.exchange(ClientRequest.from(request).url(base.resolve(target)).build());
                }).build();
    }

    @AfterEach
    void stopHttpServer() {
        releaseResponse.countDown();
        server.stop(0);
    }

    @Test
    void telegramUsesOnePlainTextPostRegardlessOfProviderProse() throws IOException {
        var telegram = telegram();
        reply(400, "{\"ok\":false,\"error_code\":400,\"description\":\"Bad Request: can't parse entities\"}");
        reply(200, "{ \"ok\" : true, \"result\" : {\"message_id\":42} }");
        reply(429, "{\"ok\":false,\"error_code\":429}");
        reply(200, "{\"ok\":true}");
        reply(200, "{\"ok\":false,\"error_code\":400,\"description\":\"Bad Request: can't parse entities\"}");

        assertEquals(PUSH_FAILED, telegram.pushMessageWithOutcome("-123", "Example *text"));
        assertEquals(1, requests.size());
        assertEquals(DELIVERED, telegram.pushMessageWithOutcome("-123", "another message"));
        assertEquals(PUSH_FAILED, telegram.pushMessageWithOutcome("-123", "rate limited"));
        assertEquals(UNKNOWN, telegram.pushMessageWithOutcome("-123", "no message id"));
        assertEquals(PUSH_FAILED, telegram.pushMessageWithOutcome("-123", "rejected"));
        assertEquals(INVALID_TARGET, telegram.pushMessageWithOutcome("", "message"));
        assertEquals(INVALID_TARGET, telegram.pushMessageWithOutcome("999", "message"));
        assertEquals(INVALID_MESSAGE, telegram.pushMessageWithOutcome("-123", " "));
        assertEquals(5, requests.size());
        assertEquals("/sendMessage", requests.get(0).uri().getPath());
        assertEquals(-123, requests.get(0).json().path("chat_id").intValue());
        assertEquals("Example *text", requests.get(0).json().path("text").textValue());
        for (Request request : requests) assertFalse(request.json().has("parse_mode"));
    }

    @Test
    void telegramDroppedAndTimedOutAcknowledgementsNeverCauseAnotherPost() {
        var telegram = telegram();
        responses.add(new Response(0, ""));
        assertEquals(UNKNOWN, telegram.pushMessageWithOutcome("123", "server closes after reading"));
        responses.add(new Response(-1, ""));
        assertEquals(UNKNOWN, telegram.pushMessageWithOutcome("123", "server stalls after reading"));
        assertEquals(2, requests.size());
    }

    @Test
    void discordChecksMessageIdRejectsErrorsAndDisablesAutomaticMentions() throws IOException {
        var discord = discord();
        reply(200, "{\"id\":\"123\"}");
        reply(403, "{\"code\":50013,\"message\":\"Missing Permissions\"}");
        reply(404, "{\"code\":10003}");
        reply(429, "{\"retry_after\":1.5}");
        reply(200, "<html>not Discord</html>");
        reply(503, "{}");

        assertEquals(DELIVERED, discord.pushMessageWithOutcome("789", "@everyone An alert"));
        for (int n = 0; n < 3; n++) {
            assertEquals(PUSH_FAILED, discord.pushMessageWithOutcome("789", "notification"));
        }
        assertEquals(UNKNOWN, discord.pushMessageWithOutcome("789", "notification"));
        assertEquals(UNKNOWN, discord.pushMessageWithOutcome("789", "notification"));
        assertEquals(INVALID_TARGET, discord.pushMessageWithOutcome("not-a-snowflake", "notification"));
        assertEquals(INVALID_TARGET, discord.pushMessageWithOutcome("888", "notification"));
        assertEquals(6, requests.size());
        assertEquals("/channels/789/messages", requests.get(0).uri().getPath());
        assertTrue(requests.get(0).json().path("allowed_mentions").path("parse").isArray());
        assertEquals(0, requests.get(0).json().path("allowed_mentions").path("parse").size());
    }

    @Test
    void discordPrivateReplyDisablesMentionsAndNeverRetriesOnServerError() throws IOException {
        var discord = discord();
        ExecutorService workers = mock(ExecutorService.class);
        doAnswer(call -> {
            call.getArgument(0, Runnable.class).run();
            return null;
        }).when(workers).execute(any());
        var generation = discord.activate("token", client, workers);
        when(config.routeMessage(eq("discord"), eq("hello"), eq("789:222"), notNull())).thenReturn(() -> "@everyone <@222>");
        reply(200, "[]");
        reply(200, """
                [{"channel_id":"789","id":"21","author":{"id":"222"},"content":"hello"}]""");
        String metadata = """
                {"type":1,"id":"789","recipients":[{"id":"222"}]}""";
        reply(200, metadata);
        reply(200, metadata);
        reply(503, "{}");
        generation.poll("789");
        generation.poll("789");

        assertEquals(5, requests.size());
        JsonNode sent = requests.get(4).json();
        assertEquals("@everyone <@222>", sent.path("content").textValue());
        assertEquals(JSON.createArrayNode(), sent.path("allowed_mentions").path("parse"));
    }

    private TelegramBotService telegram() {
        when(config.getConfigValue("ai.channel.telegram.enabled")).thenReturn("true");
        when(config.decryptConfig("ai.channel.telegram.bot-token")).thenReturn("token");
        when(config.getConfigValue("ai.channel.telegram.allowed-chat-ids")).thenReturn("-123,123");
        var bot = new TelegramBotService(config, JSON);
        bot.activate("token", client, mock(ExecutorService.class));
        return bot;
    }

    private DiscordBotService discord() {
        when(config.getConfigValue("ai.channel.discord.enabled")).thenReturn("true");
        when(config.decryptConfig("ai.channel.discord.bot-token")).thenReturn("token");
        when(config.getConfigValue("ai.channel.discord.allowed-channel-ids")).thenReturn("789");
        var bot = new DiscordBotService(config);
        bot.activate("token", client, mock(ExecutorService.class));
        return bot;
    }

    @Test
    void slackUsesItsOneConfiguredWebhookAndRequiresPlainOk() {
        var slack = new SlackBotService(config);
        running(slack);
        ReflectionTestUtils.setField(slack, "webhookUrl", base + "/slack");
        var configs = mock(SystemConfigRepository.class);
        var enabled = mock(SystemConfig.class);
        when(enabled.getConfigValue()).thenReturn("true");
        when(configs.findByConfigKey("ai.channel.slack.enabled")).thenReturn(Optional.of(enabled));
        var legacyList = mock(SystemConfig.class);
        when(legacyList.getConfigValue()).thenReturn("channel-123, channel-456, channel-789");
        when(configs.findByConfigKey("ai.channel.slack.allowed-channel-ids"))
                .thenReturn(Optional.of(legacyList));
        var router = new ChannelMessageRouter(List.of(slack), configs, mock(CryptoUtils.class));
        router.init();
        reply(200, "ok");
        reply(200, "{\"ok\":true}");
        reply(204, "");
        reply(404, "no_service");

        var receipt = router.pushMessageDetailed("slack", "notification");
        assertEquals(DELIVERED, receipt.outcome());
        assertEquals(1, receipt.targets().size());
        assertEquals(UNKNOWN, router.pushMessage("slack", "notification"));
        assertEquals(UNKNOWN, router.pushMessage("slack", "notification"));
        assertEquals(PUSH_FAILED, router.pushMessage("slack", "notification"));
        assertEquals(4, requests.size());
        verify(configs, never()).findByConfigKey("ai.channel.slack.allowed-channel-ids");
    }

    @Test
    void wecomChecksBusinessCodeAndLimitsUtf8TextToTwoKiB() throws IOException {
        var wecom = new WeComBotService(config, JSON);
        running(wecom);
        assertEquals(NOT_CONFIGURED, wecom.pushMessageWithOutcome("webhook", "notification"));
        ReflectionTestUtils.setField(wecom, "webhookUrl", base + "/wecom?key=test-key");
        reply(200, "{\"errcode\":0,\"errmsg\":\"ok\"}");
        reply(200, "{\"errcode\":93000,\"errmsg\":\"invalid webhook\"}");
        reply(200, "{\"errcode\":false}");
        reply(200, "");

        String text = "巡检😀".repeat(500);
        assertEquals(DELIVERED, wecom.pushMessageWithOutcome("webhook", text));
        assertEquals(PUSH_FAILED, wecom.pushMessageWithOutcome("webhook", text));
        assertEquals(UNKNOWN, wecom.pushMessageWithOutcome("webhook", text));
        assertEquals(UNKNOWN, wecom.pushMessageWithOutcome("webhook", text));
        assertEquals(4, requests.size());
        String sent = requests.get(0).json().path("text").path("content").asText();
        assertTrue(sent.getBytes(StandardCharsets.UTF_8).length <= 2048);
        assertTrue(sent.endsWith("..."));
        assertTrue(text.startsWith(sent.substring(0, sent.length() - 3)));
    }

    @Test
    void dingtalkWebhookValidatesBusinessCodeAndEncodesTheSignatureOnce() throws Exception {
        var ding = new DingtalkBotService(config, JSON, client);
        when(config.decryptConfig("ai.channel.dingtalk.webhook-url")).thenReturn(base + "/ding?access_token=test-key");
        when(config.decryptConfig("ai.channel.dingtalk.secret")).thenReturn("test-signing-key");
        ding.start();
        reply(200, "{\"errcode\":\"0\",\"errmsg\":\"ok\"}");
        reply(200, "{\"errcode\":310000,\"errmsg\":\"sign not match\"}");
        reply(200, "{}");

        assertEquals(DELIVERED, ding.pushMessageWithOutcome("webhook", "notification"));
        assertEquals(PUSH_FAILED, ding.pushMessageWithOutcome("webhook", "notification"));
        assertEquals(UNKNOWN, ding.pushMessageWithOutcome("webhook", "notification"));
        assertEquals(INVALID_TARGET, ding.pushMessageWithOutcome("bogus:group-123", "notification"));
        assertEquals(3, requests.size());
        assertEquals("test-key", requests.get(0).query("access_token"));
        String timestamp = requests.get(0).query("timestamp");
        assertEquals(13, timestamp.length());
        assertEquals(hmac("test-signing-key", timestamp + "\ntest-signing-key"), requests.get(0).query("sign"));
    }

    @Test
    void dingtalkStreamChecksGroupReceiptAndSingleUserRejectionLists() throws IOException {
        var ding = new DingtalkBotService(config, JSON, client);
        directMode("dingtalk", "test-app");
        ding.start();
        assertTrue(requests.isEmpty());
        reply(200, DING_TOKEN);
        reply(200, "{\"processQueryKey\":\"ack-1\"}");
        reply(200, "{\"processQueryKey\":\"ack-2\",\"invalidStaffIdList\":[],\"flowControlledStaffIdList\":[]}");
        reply(200, "{\"processQueryKey\":\"ack-3\",\"invalidStaffIdList\":[\"staff-123\"]}");
        reply(200, "{\"processQueryKey\":\"ack-4\",\"flowControlledStaffIdList\":[\"staff-123\"]}");
        reply(400, "{\"code\":\"unknown.send.result\"}");

        assertEquals(DELIVERED, ding.pushMessageWithOutcome("group:cid123==", "巡检\"".repeat(5000)));
        assertEquals(DELIVERED, ding.pushMessageWithOutcome("user:staff-123", "notification"));
        assertEquals(PUSH_FAILED, ding.pushMessageWithOutcome("user:staff-123", "notification"));
        assertEquals(PUSH_FAILED, ding.pushMessageWithOutcome("user:staff-123", "notification"));
        assertEquals(UNKNOWN, ding.pushMessageWithOutcome("group:cid123==", "notification"));
        assertEquals(INVALID_TARGET, ding.pushMessageWithOutcome("user: ", "notification"));
        assertEquals(INVALID_TARGET, ding.pushMessageWithOutcome("chat:123", "notification"));
        assertEquals(6, requests.size());
        var group = requests.get(1);
        assertEquals("/v1.0/robot/groupMessages/send", group.uri().getPath());
        assertEquals("test-access-token", group.authorization());
        assertEquals("cid123==", group.json().path("openConversationId").asText());
        String msgParam = group.json().path("msgParam").asText();
        assertTrue(msgParam.getBytes(StandardCharsets.UTF_8).length <= 15_000);
        assertTrue(JSON.readTree(msgParam).path("content").asText().endsWith("..."));
        var user = requests.get(2);
        assertEquals("/v1.0/robot/oToMessages/batchSend", user.uri().getPath());
        assertEquals("staff-123", user.json().path("userIds").path(0).asText());
    }

    @Test
    void feishuWebhookValidatesBusinessCodeAndSizesTheCompleteSignedJson() throws Exception {
        var feishu = new FeishuBotService(config, JSON, client);
        when(config.decryptConfig("ai.channel.feishu.webhook-url")).thenReturn(base + "/feishu");
        when(config.decryptConfig("ai.channel.feishu.secret")).thenReturn("test-signing-key");
        feishu.start();
        reply(200, "{\"code\":0,\"data\":{}}");
        reply(200, "{\"code\":19021,\"StatusCode\":0}");
        reply(200, "{\"StatusCode\":0}");
        reply(200, "{\"code\":0} trailing data");

        assertEquals(DELIVERED, feishu.pushMessageWithOutcome("webhook", "巡检😀\"\\\n".repeat(5000)));
        assertEquals(PUSH_FAILED, feishu.pushMessageWithOutcome("webhook", "notification"));
        assertEquals(DELIVERED, feishu.pushMessageWithOutcome("webhook", "legacy response"));
        assertEquals(UNKNOWN, feishu.pushMessageWithOutcome("webhook", "malformed response"));
        assertEquals(4, requests.size());
        var webhook = requests.get(0);
        assertTrue(webhook.body().length <= 20_000);
        var payload = webhook.json();
        String timestamp = payload.path("timestamp").asText();
        assertEquals(10, timestamp.length());
        assertEquals(hmac(timestamp + "\ntest-signing-key", ""), payload.path("sign").asText());
        assertTrue(payload.path("content").path("text").asText().endsWith("..."));
    }

    @Test
    void feishuStreamRequiresAnAcceptedMessageIdAndKeepsInProgressUnknown() throws IOException {
        var feishu = new FeishuBotService(config, JSON, client);
        directMode("feishu", "test-app");
        feishu.start();
        assertTrue(requests.isEmpty());
        reply(200, "{\"code\":999,\"tenant_access_token\":\"must-not-be-used\"}");
        reply(200, FEISHU_TOKEN);
        reply(200, "{\"code\":0,\"data\":{\"message_id\":\"om_test\"}}");
        reply(200, "{\"code\":0,\"data\":{}}");
        reply(200, "{\"code\":230013}");
        reply(400, "{\"code\":230049}");

        assertEquals(AUTH_UNAVAILABLE, feishu.pushMessageWithOutcome("chat:oc_123", "notification"));
        assertEquals(DELIVERED, feishu.pushMessageWithOutcome("chat:oc_123", "notification"));
        assertEquals(UNKNOWN, feishu.pushMessageWithOutcome("user:ou_123", "notification"));
        assertEquals(PUSH_FAILED, feishu.pushMessageWithOutcome("user:ou_123", "notification"));
        assertEquals(UNKNOWN, feishu.pushMessageWithOutcome("user:ou_123", "notification"));
        assertEquals(INVALID_TARGET, feishu.pushMessageWithOutcome("chat:ou_123", "notification"));
        assertEquals(6, requests.size());
        assertEquals("Bearer test-tenant-token", requests.get(2).authorization());
        assertEquals("chat_id", requests.get(2).query("receive_id_type"));
        assertEquals("oc_123", requests.get(2).json().path("receive_id").asText());
        assertEquals("notification", JSON.readTree(requests.get(2).json().path("content").asText()).path("text").asText());
        assertEquals("open_id", requests.get(3).query("receive_id_type"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"dingtalk", "feishu"})
    void startIsLocalAndOnlyAnExplicitWebhookOrBlankTargetListUsesTheWebhook(String channel) {
        var bot = adapter(channel, client);
        String prefix = "ai.channel." + channel + ".";
        assertEquals(CHANNEL_NOT_RUNNING, bot.pushMessageWithOutcome("webhook", "test"));
        when(config.getConfigValue(prefix + "mode")).thenReturn("stream");
        when(config.decryptConfig(prefix + "webhook-url")).thenReturn(base + "/webhook");
        bot.start();
        assertFalse(bot.isRunning());
        directMode(channel, "app");
        bot.start();
        assertTrue(bot.isRunning());
        assertTrue(bot.isStreamMode());
        assertTrue(requests.isEmpty());

        var configs = mock(SystemConfigRepository.class);
        var enabled = mock(SystemConfig.class);
        when(enabled.getConfigValue()).thenReturn("true");
        when(configs.findByConfigKey(prefix + "enabled")).thenReturn(Optional.of(enabled));
        var targets = mock(SystemConfig.class);
        when(targets.getConfigValue()).thenReturn("user:ou_1,webhook", " ", "user:ou_1");
        when(configs.findByConfigKey(prefix + "push-targets")).thenReturn(Optional.of(targets));
        var router = new ChannelMessageRouter(List.of(bot), configs, mock(CryptoUtils.class));
        router.init();
        String webhookAck = "dingtalk".equals(channel) ? "{\"errcode\":0}" : "{\"code\":0}";
        reply(403, "{}");
        reply(200, webhookAck);
        reply(200, webhookAck);
        reply(403, "{}");
        var mixed = router.pushMessageDetailed(channel, "test");
        assertEquals(AUTH_UNAVAILABLE, mixed.targets().get("target-1"));
        assertEquals(DELIVERED, mixed.targets().get("target-2"));
        assertEquals(DELIVERED, router.pushMessage(channel, "test"));
        assertEquals(AUTH_UNAVAILABLE, router.pushMessage(channel, "test"));
        assertEquals(4, requests.size());
        assertEquals("/webhook", requests.get(1).uri().getPath());
        assertEquals("/webhook", requests.get(2).uri().getPath());
        bot.stop();
        assertFalse(bot.isStreamMode());
        assertEquals(CHANNEL_NOT_RUNNING, router.pushMessage(channel, "test"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"dingtalk", "feishu"})
    void replacementDoesNotWaitForOrReuseAnOldToken(String channel) throws Exception {
        boolean ding = channel.equals("dingtalk");
        var pending = Sinks.<ClientResponse>one();
        var loading = new CountDownLatch(1);
        var first = new AtomicBoolean(true);
        var http = client.mutate().filter((request, next) -> {
            if (!first.compareAndSet(true, false)) return next.exchange(request);
            loading.countDown();
            return pending.asMono();
        }).build();
        var bot = adapter(channel, http);
        directMode(channel, "old");
        bot.start();
        var old = CompletableFuture.supplyAsync(() -> bot.pushMessageWithOutcome("user:ou_1", "old message"));
        String token = ding ? DING_TOKEN : FEISHU_TOKEN;
        String ack = ding ? "{\"processQueryKey\":\"ack\"}" : "{\"code\":0,\"data\":{\"message_id\":\"ack\"}}";
        try {
            assertTrue(loading.await(5, TimeUnit.SECONDS));
            bot.stop();
            directMode(channel, "new");
            bot.start();
            reply(200, token);
            reply(200, ack);
            assertEquals(DELIVERED, bot.pushMessageWithOutcome("user:ou_1", "new message"));
        } finally {
            pending.tryEmitValue(ClientResponse.create(HttpStatus.OK).body(token.replace("test-", "obsolete-")).build());
        }
        assertEquals(CHANNEL_NOT_RUNNING, old.get(5, TimeUnit.SECONDS));
        reply(200, ack);
        assertEquals(DELIVERED, bot.pushMessageWithOutcome("user:ou_1", "still new"));
        assertEquals(3, requests.size());
        assertEquals("new-id", requests.get(0).json().path(ding ? "appKey" : "app_id").textValue());
        assertEquals("new-secret", requests.get(0).json().path(ding ? "appSecret" : "app_secret").textValue());
        String auth = ding ? "test-access-token" : "Bearer test-tenant-token";
        assertEquals(auth, requests.get(1).authorization());
        assertEquals(auth, requests.get(2).authorization());
    }

    @ParameterizedTest
    @ValueSource(strings = {"dingtalk", "feishu"})
    void subscriptionFenceRejectsStaleDispatchButDoesNotRewriteLostAcknowledgements(String channel) {
        var beforeDispatch = new AtomicBoolean();
        var ref = new java.util.concurrent.atomic.AtomicReference<BotChannelService>();
        var http = client.mutate().filter((request, next) -> {
            if (request.url().getPath().equals("/webhook") || request.headers().containsHeader("Authorization")
                    || request.headers().containsHeader("x-acs-dingtalk-access-token")) {
                if (beforeDispatch.get()) ref.get().start();
                else return next.exchange(request).doOnError(failure -> ref.get().stop());
            }
            return next.exchange(request);
        }).build();
        var bot = adapter(channel, http);
        ref.set(bot);
        directMode(channel, "app");
        bot.start();
        beforeDispatch.set(true);
        reply(200, channel.equals("dingtalk") ? DING_TOKEN : FEISHU_TOKEN);
        assertEquals(CHANNEL_NOT_RUNNING, bot.pushMessageWithOutcome("user:ou_1", "old"));
        assertEquals(CHANNEL_NOT_RUNNING, bot.pushMessageWithOutcome("webhook", "old"));
        assertEquals(1, requests.size());
        beforeDispatch.set(false);
        reply(0, "");
        assertEquals(UNKNOWN, bot.pushMessageWithOutcome("webhook", "attempted"));
        assertFalse(bot.isRunning());
        assertEquals(2, requests.size());
    }

    private BotChannelService adapter(String channel, WebClient http) {
        return "dingtalk".equals(channel) ? new DingtalkBotService(config, JSON, http)
                : new FeishuBotService(config, JSON, http);
    }

    private void directMode(String channel, String credentials) {
        String prefix = "ai.channel." + channel + ".";
        String app = prefix + ("dingtalk".equals(channel) ? "client-" : "app-");
        when(config.getConfigValue(prefix + "mode")).thenReturn("stream");
        when(config.decryptConfig(app + "id")).thenReturn(credentials + "-id");
        when(config.decryptConfig(app + "secret")).thenReturn(credentials + "-secret");
        when(config.decryptConfig(prefix + "webhook-url")).thenReturn(base + "/webhook");
    }

    private void reply(int status, String body) {
        responses.add(new Response(status, body));
    }

    private void respond(HttpExchange exchange) throws IOException {
        try (exchange) {
            String token = exchange.getRequestHeaders().getFirst("x-acs-dingtalk-access-token");
            requests.add(new Request(exchange.getRequestURI(), exchange.getRequestBody().readAllBytes(),
                    token != null ? token : exchange.getRequestHeaders().getFirst("Authorization")));
            Response response = responses.poll();
            if (response == null || response.status() == 0) return;
            if (response.status() == -1) {
                try {
                    releaseResponse.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
                return;
            }
            byte[] body = response.body().getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(response.status(), body.length == 0 ? -1 : body.length);
            if (body.length != 0) exchange.getResponseBody().write(body);
        }
    }

    private static void running(BotChannelService channel) {
        ((AtomicBoolean) ReflectionTestUtils.getField(channel, "running")).set(true);
    }

    private static String hmac(String key, String message) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return Base64.getEncoder().encodeToString(mac.doFinal(message.getBytes(StandardCharsets.UTF_8)));
    }

    private record Response(int status, String body) { }

    private record Request(URI uri, byte[] body, String authorization) {
        JsonNode json() throws IOException {
            return JSON.readTree(body);
        }

        String query(String name) {
            for (String parameter : uri.getRawQuery().split("&")) {
                if (parameter.startsWith(name + "=")) {
                    return URLDecoder.decode(parameter.substring(name.length() + 1), StandardCharsets.UTF_8);
                }
            }
            throw new AssertionError("Missing query parameter " + name);
        }
    }
}
