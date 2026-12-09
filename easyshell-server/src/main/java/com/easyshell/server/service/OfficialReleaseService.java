package com.easyshell.server.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;

@Service
public class OfficialReleaseService {
    private static final String CACHE_KEY = "stable";
    private static final Pattern STABLE_VERSION =
            Pattern.compile("(0|[1-9]\\d{0,8})\\.(0|[1-9]\\d{0,8})\\.(0|[1-9]\\d{0,8})");
    private static final List<String> RELEASE_ASSETS = List.of("easyshell-deploy.tar.gz", "install.sh", "SHA256SUMS");

    private final Cache<String, Optional<String>> release = Caffeine.newBuilder()
            .maximumSize(1)
            .expireAfterWrite(Duration.ofMinutes(5))
            .build();
    private final RestClient website;
    private final RestClient github;
    private final ObjectMapper objectMapper;

    @Autowired
    public OfficialReleaseService(@Value("${easyshell.release.base-url:https://easyshell.ai}") String baseUrl,
                                  ObjectMapper objectMapper) {
        this(baseUrl, "https://api.github.com", objectMapper);
    }

    OfficialReleaseService(String baseUrl, String githubBaseUrl, ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
        website = releaseClient(baseUrl);
        github = releaseClient(githubBaseUrl);
    }

    private static RestClient releaseClient(String baseUrl) {
        var factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(2));
        factory.setReadTimeout(Duration.ofSeconds(5));
        return RestClient.builder().baseUrl(baseUrl.replaceAll("/+$", "")).requestFactory(factory).build();
    }

    public Optional<String> latestVersion() {
        return release.get(CACHE_KEY, key -> fetchLatestVersion());
    }

    private Optional<String> fetchLatestVersion() {
        return fetch(website, "/api/v1/releases/latest")
                .flatMap(response -> stableVersion(response.path("data").path("version").asText("")))
                .or(() -> fetch(github, "/repos/easyshell-ai/easyshell/releases/latest")
                        .flatMap(OfficialReleaseService::githubVersion));
    }

    private static Optional<String> githubVersion(JsonNode response) {
        if (!response.path("draft").isBoolean() || response.path("draft").asBoolean()
                || !response.path("prerelease").isBoolean() || response.path("prerelease").asBoolean()
                || !response.path("assets").isArray()) {
            return Optional.empty();
        }
        var uploaded = new HashSet<String>();
        for (JsonNode asset : response.path("assets")) {
            if ("uploaded".equals(asset.path("state").asText())) {
                uploaded.add(asset.path("name").asText());
            }
        }
        String tag = response.path("tag_name").asText("");
        return tag.startsWith("v") && uploaded.containsAll(RELEASE_ASSETS)
                ? stableVersion(tag.substring(1)) : Optional.empty();
    }

    private static Optional<String> stableVersion(String version) {
        return STABLE_VERSION.matcher(version).matches() ? Optional.of(version) : Optional.empty();
    }

    private Optional<JsonNode> fetch(RestClient client, String path) {
        try {
            String raw = client.get()
                    .uri(path)
                    .accept(MediaType.APPLICATION_JSON)
                    .header("User-Agent", "EasyShell-Release/1.0")
                    .retrieve().body(String.class);
            return raw == null ? Optional.empty() : Optional.ofNullable(objectMapper.readTree(raw));
        } catch (RestClientException | JsonProcessingException unavailable) {
            return Optional.empty();
        }
    }
}
