package com.easyshell.server.controller;

import com.easyshell.server.common.result.R;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.client.RestClient;
import org.springframework.web.util.UriComponentsBuilder;
import lombok.extern.slf4j.Slf4j;

import java.time.Duration;
import java.util.Locale;
import java.util.Map;

/**
 * Read-only bridge to the official EasyShell script marketplace.
 *
 * The browser never talks to the public marketplace directly: keeping the call
 * server-side avoids a CSP exception, gives us a fixed egress destination, and
 * keeps the marketplace host configurable for private deployments.
 */
@Slf4j
@RestController
@RequestMapping("/api/v1/market")
@PreAuthorize("hasRole('USER')")
public class MarketController {

    private final RestClient client;
    private final ObjectMapper objectMapper;
    private final String baseUrl;

    public MarketController(@Value("${easyshell.market.base-url:https://easyshell.ai}") String baseUrl,
                            ObjectMapper objectMapper) {
        this.baseUrl = baseUrl.replaceAll("/+$", "");
        this.objectMapper = objectMapper;
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(4));
        factory.setReadTimeout(Duration.ofSeconds(8));
        this.client = RestClient.builder().requestFactory(factory).build();
    }

    @GetMapping("/scripts")
    public R<JsonNode> scripts(
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "24") int limit,
            @RequestParam(required = false) String q,
            @RequestParam(required = false) String category,
            @RequestParam(required = false) String os,
            @RequestParam(defaultValue = "downloads") String sort) {
        int safePage = Math.max(1, page);
        int safeLimit = Math.min(48, Math.max(1, limit));
        String safeSort = switch (sort) {
            case "newest", "oldest", "stars", "downloads" -> sort;
            default -> "downloads";
        };
        String safeCategory = optionalToken(category);
        String safeQuery = q == null ? "" : q.trim();
        if (safeQuery.length() > 100) safeQuery = safeQuery.substring(0, 100);
        String safeOS = os == null ? "" : os.trim().toLowerCase(Locale.ROOT);
        if (!safeOS.isEmpty() && !safeOS.matches("[a-z0-9][a-z0-9-]{0,31}")) {
            return R.fail(400, "Invalid operating system", "MARKET_INVALID_OS");
        }

        UriComponentsBuilder builder = UriComponentsBuilder.fromUriString(baseUrl)
                .path("/api/v1/scripts")
                .queryParam("page", safePage)
                .queryParam("limit", safeLimit)
                .queryParam("sort", safeSort);
        if (safeCategory != null) builder.queryParam("category", safeCategory);
        if (!safeQuery.isEmpty()) builder.queryParam("q", "{q}");
        if (!safeOS.isEmpty()) builder.queryParam("os", safeOS);

        try {
            String raw = client.get()
                    .uri(builder.encode().buildAndExpand(Map.of("q", safeQuery)).toUri())
                    .header("Accept", "application/json")
                    .header("User-Agent", "EasyShell-Market/2.0")
                    .retrieve()
                    .body(String.class);
            JsonNode body = raw == null ? null : objectMapper.readTree(raw);
            if (body == null || !body.has("data")) {
                return R.fail(502, "Marketplace returned an invalid response", "MARKET_INVALID_RESPONSE");
            }
            return R.ok(body);
        } catch (org.springframework.web.client.HttpClientErrorException.BadRequest badRequest) {
            if (!safeOS.isEmpty()) {
                return R.fail(400, "Unsupported marketplace operating system filter", "MARKET_INVALID_OS");
            }
            return R.fail(502, "Marketplace rejected the request", "MARKET_INVALID_RESPONSE");
        } catch (Exception unavailable) {
            log.warn("Script marketplace request failed: {}", unavailable.getMessage());
            return R.fail(502, "The script marketplace is unavailable", "MARKET_UNAVAILABLE");
        }
    }

    @GetMapping("/scripts/{slug}")
    public R<JsonNode> script(@org.springframework.web.bind.annotation.PathVariable String slug) {
        if (slug == null || !slug.matches("[a-z0-9-]{1,200}")) {
            return R.fail(400, "Invalid marketplace slug", "MARKET_INVALID_SLUG");
        }
        try {
            String raw = client.get()
                    .uri(baseUrl + "/api/v1/scripts/" + slug)
                    .header("Accept", "application/json")
                    .header("User-Agent", "EasyShell-Market/2.0")
                    .retrieve()
                    .body(String.class);
            JsonNode body = raw == null ? null : objectMapper.readTree(raw);
            JsonNode data = body == null ? null : body.get("data");
            if (data == null || !data.isObject()) {
                return R.fail(404, "Marketplace script not found", "MARKET_SCRIPT_NOT_FOUND");
            }
            return R.ok(data);
        } catch (org.springframework.web.client.HttpClientErrorException.NotFound notFound) {
            return R.fail(404, "Marketplace script not found", "MARKET_SCRIPT_NOT_FOUND");
        } catch (Exception unavailable) {
            log.warn("Script marketplace detail request failed: {}", unavailable.getMessage());
            return R.fail(502, "The script marketplace is unavailable", "MARKET_UNAVAILABLE");
        }
    }

    private static String optionalToken(String value) {
        if (value == null) return null;
        String trimmed = value.trim();
        return trimmed.matches("[a-z_]{1,32}") ? trimmed : null;
    }
}
