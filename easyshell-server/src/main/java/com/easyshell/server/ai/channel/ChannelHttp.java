package com.easyshell.server.ai.channel;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import com.fasterxml.jackson.databind.node.MissingNode;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;
import reactor.netty.http.client.HttpClient;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Function;

/** Shared channel HTTP defaults: bounded connect/response time, no per-call client creation. */
public final class ChannelHttp {
    private ChannelHttp() { }

    private static final Duration SEND_TIMEOUT = Duration.ofSeconds(15);
    private static final WebClient TEMPLATE = builder(Duration.ofSeconds(30)).build();
    private static final ObjectReader JSON = new ObjectMapper()
            .readerFor(JsonNode.class).with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
                    DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY);
    private static final String STALE = ChannelHttp.class.getName() + ".stale";

    static WebClient.Builder builder(Duration responseTimeout) {
        return WebClient.builder().clientConnector(new ReactorClientHttpConnector(HttpClient.create()
                .disableRetry(true)
                .responseTimeout(responseTimeout)
                .option(io.netty.channel.ChannelOption.CONNECT_TIMEOUT_MILLIS, 5_000)));
    }

    public static WebClient create() {
        return TEMPLATE;
    }

    /** Check the credential generation at subscription, after asynchronous request preparation. */
    static WebClient forGeneration(WebClient client, BooleanSupplier current) {
        return client.mutate().filter((request, next) -> Mono.defer(() -> {
            if (current.getAsBoolean()) return next.exchange(request);
            request.attribute(STALE).ifPresent(flag -> ((AtomicBoolean) flag).set(true));
            return Mono.empty();
        })).build();
    }

    /** Distinguish a withheld send from a lost receipt after dispatch. */
    static PushOutcome deliver(WebClient.RequestHeadersSpec<?> request, Function<Response, PushOutcome> receipt) {
        var stale = new AtomicBoolean();
        var response = exchange(request.attribute(STALE, stale));
        return stale.get() ? PushOutcome.CHANNEL_NOT_RUNNING : receipt.apply(response);
    }

    static Response exchange(WebClient.RequestHeadersSpec<?> request) {
        try {
            var result = request.exchangeToMono(response -> response.bodyToMono(String.class)
                            .defaultIfEmpty("")
                            .map(body -> new Response(response.statusCode().value(), body)))
                    .block(SEND_TIMEOUT);
            return result == null ? new Response(0, "") : result;
        } catch (RuntimeException failed) {
            // A timeout or disconnect may happen after the platform received the request.
            // Do not log the exception: it can include a credential-bearing request URL.
            return new Response(0, "");
        }
    }

    static URI webhookUri(String url) {
        if (url == null || url.isBlank()) return null;
        try {
            URI uri = URI.create(url.trim());
            if (uri.getHost() != null && uri.getUserInfo() == null && uri.getFragment() == null
                    && ("https".equalsIgnoreCase(uri.getScheme()) || "http".equalsIgnoreCase(uri.getScheme()))) {
                return uri;
            }
        } catch (IllegalArgumentException invalid) {
            // Configuration values can contain credentials.
        }
        return null;
    }

    record Response(int status, String body) {
        boolean successful() {
            return status >= 200 && status < 300;
        }

        PushOutcome outcome(Function<Response, PushOutcome> onSuccess) {
            if (successful()) return onSuccess.apply(this);
            if (status >= 400 && status < 500 && status != 408 && status != 499) {
                return PushOutcome.PUSH_FAILED;
            }
            return PushOutcome.UNKNOWN;
        }

        JsonNode json() {
            try {
                JsonNode parsed = JSON.readValue(body);
                return parsed == null ? MissingNode.getInstance() : parsed;
            } catch (JsonProcessingException malformed) {
                return MissingNode.getInstance();
            }
        }
    }

    static PushOutcome codeOutcome(JsonNode code) {
        // DingTalk documents both a number and a numeric string in its webhook contract.
        if (code.isIntegralNumber() || code.isTextual() && code.textValue().matches("-?\\d+")) {
            return "0".equals(code.asText()) ? PushOutcome.DELIVERED : PushOutcome.PUSH_FAILED;
        }
        return PushOutcome.UNKNOWN;
    }

    static boolean hasText(JsonNode value) {
        return value.isTextual() && !value.textValue().isBlank();
    }

    static String truncateCharacters(String text, int limit) {
        if (text.length() <= limit) return text;
        int end = limit - 3;
        if (Character.isHighSurrogate(text.charAt(end - 1))) end--;
        return text.substring(0, end) + "...";
    }

    static String truncateUtf8(String text, int limit) {
        if (text.getBytes(StandardCharsets.UTF_8).length <= limit) return text;
        int end = 0;
        int remaining = limit - 3;
        while (end < text.length()) {
            int point = text.codePointAt(end);
            int width = point <= 0x7f ? 1 : point <= 0x7ff ? 2 : point <= 0xffff ? 3 : 4;
            if (width > remaining) break;
            end += Character.charCount(point);
            remaining -= width;
        }
        return text.substring(0, end) + "...";
    }

    /** Limits the wire JSON, including escaping and envelope/signature bytes. */
    static byte[] boundedTextJson(ObjectMapper mapper, String text, int limit, Function<String, ?> payload)
            throws JsonProcessingException {
        String candidate = truncateCharacters(text, limit);
        byte[] encoded = mapper.writeValueAsBytes(payload.apply(candidate));
        if (encoded.length <= limit) return encoded;

        byte[] best = mapper.writeValueAsBytes(payload.apply("..."));
        int low = 1;
        int high = candidate.codePointCount(0, candidate.length()) - 1;
        while (low <= high) {
            int count = (low + high) / 2;
            int end = candidate.offsetByCodePoints(0, count);
            encoded = mapper.writeValueAsBytes(payload.apply(candidate.substring(0, end) + "..."));
            if (encoded.length <= limit) {
                best = encoded;
                low = count + 1;
            } else {
                high = count - 1;
            }
        }
        return best;
    }
}
