package com.easyshell.server.ai.service;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.entity.SystemConfig;
import com.easyshell.server.repository.SystemConfigRepository;
import com.easyshell.server.util.CryptoUtils;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.apache.hc.client5.http.classic.methods.HttpGet;
import org.apache.hc.core5.http.HttpEntity;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Bounded, provider-specific model discovery. This is deliberately separate from chat/embedding
 * construction: a discovered model is not proof that inference, tools or embeddings work.
 */
@Slf4j
@Service
public class ProviderModelDiscoveryService {
    private static final Duration READ_TIMEOUT = Duration.ofSeconds(15);
    private static final int MAX_RESPONSE_BYTES = 2 * 1024 * 1024;
    private static final int MAX_MODELS = 2_000;
    private static final Set<String> PROVIDERS = Set.of("openai", "anthropic", "ollama", "gemini", "github-copilot");

    private final SystemConfigRepository systemConfigRepository;
    private final CryptoUtils cryptoUtils;
    private final ObjectMapper objectMapper;
    private final CopilotAuthService copilotAuthService;
    private final ModelOutboundPolicy modelOutboundPolicy;

    public ProviderModelDiscoveryService(SystemConfigRepository systemConfigRepository,
                                         CryptoUtils cryptoUtils,
                                         ObjectMapper objectMapper,
                                         @Lazy CopilotAuthService copilotAuthService,
                                         ModelOutboundPolicy modelOutboundPolicy) {
        this.systemConfigRepository = systemConfigRepository;
        this.cryptoUtils = cryptoUtils;
        this.objectMapper = objectMapper;
        this.copilotAuthService = copilotAuthService;
        this.modelOutboundPolicy = modelOutboundPolicy;
    }

    public record ConnectionSpec(String protocol, String baseUrl, String apiKey) { }
    public record DiscoveredModel(String id, String name, ModelCapabilities capabilities) {
        public DiscoveredModel(String id, String name) { this(id, name, ModelCapabilities.UNKNOWN); }

        Map<String, Object> preview() {
            return Map.of("id", id, "name", name, "capabilities", capabilities);
        }
    }

    public List<Map<String, Object>> listSaved(String provider) {
        if (provider == null || !PROVIDERS.contains(provider)) {
            throw new BusinessException(400, "不支持的模型供应商: " + provider);
        }
        String protocol = switch (provider) {
            case "anthropic" -> "ANTHROPIC_MESSAGES";
            case "ollama" -> "OLLAMA";
            case "gemini" -> "GEMINI_COMPATIBLE";
            case "github-copilot" -> "GITHUB_COPILOT";
            default -> "OPENAI_CHAT_COMPATIBLE";
        };
        String baseUrl = switch (provider) {
            case "openai" -> config("ai.openai.base-url");
            case "gemini" -> config("ai.gemini.base-url");
            case "ollama" -> config("ai.ollama.base-url");
            default -> null;
        };
        String apiKey = switch (provider) {
            case "openai" -> decryptOrEmpty("ai.openai.api-key");
            case "gemini" -> decryptOrEmpty("ai.gemini.api-key");
            case "anthropic" -> decryptOrEmpty("ai.anthropic.api-key");
            default -> "";
        };
        return discover(new ConnectionSpec(protocol, baseUrl, apiKey)).stream()
                .map(DiscoveredModel::preview).toList();
    }

    /** Discovery for a saved or draft connection; credentials stay in the server process. */
    public List<DiscoveredModel> discover(ConnectionSpec spec) {
        if (spec == null || spec.protocol() == null) throw new BusinessException(400, "缺少连接协议");
        return switch (spec.protocol()) {
            case "OPENAI_CHAT_COMPATIBLE" -> discoverOpenAi(spec.baseUrl(), spec.apiKey(), null);
            case "GEMINI_COMPATIBLE" -> discoverOpenAi(spec.baseUrl(), spec.apiKey(),
                    "https://generativelanguage.googleapis.com/v1beta/openai/");
            case "ANTHROPIC_MESSAGES" -> discoverAnthropic(spec.baseUrl(), spec.apiKey());
            case "OLLAMA" -> discoverOllama(spec.baseUrl());
            case "GITHUB_COPILOT" -> copilotAuthService.listModels().stream()
                    .map(model -> new DiscoveredModel(String.valueOf(model.get("id")),
                            String.valueOf(model.getOrDefault("name", model.get("id")))))
                    .toList();
            default -> throw new BusinessException(400, "不支持的连接协议: " + spec.protocol());
        };
    }

    /** OpenAI-compatible discovery uses the configured API base, never an unconditional suffix. */
    public static String modelsUrl(String baseUrl, String defaultBaseUrl) {
        String base = (baseUrl == null || baseUrl.isBlank()) ? defaultBaseUrl : baseUrl.trim();
        if (base == null || base.isBlank()) throw new BusinessException(400, "未配置 base-url，无法获取模型列表");
        String normalized = base.replaceAll("/+$", "");
        String lower = normalized.toLowerCase();
        if (lower.endsWith("/models")) return normalized;
        if (lower.matches(".*/v\\d+[a-z0-9]*/openai")) return normalized + "/models";
        if (lower.matches(".*/v\\d+[a-z0-9]*")) return normalized + "/models";
        return normalized + "/v1/models";
    }

    private List<DiscoveredModel> discoverOpenAi(String baseUrl, String apiKey, String defaultBase) {
        String url = modelsUrl(baseUrl, defaultBase);
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(url))
                .header("Accept", "application/json")
                .GET()
                .timeout(READ_TIMEOUT);
        if (apiKey != null && !apiKey.isBlank()) request.header("Authorization", "Bearer " + apiKey);
        JsonNode json = send(request.build(), "获取模型列表失败");
        JsonNode data = json.has("data") ? json.get("data") : json;
        List<DiscoveredModel> models = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        if (data.isArray()) {
            for (JsonNode node : data) {
                String id = node.path("id").asText("").trim();
                if (id.isEmpty() || !seen.add(id)) continue;
                models.add(new DiscoveredModel(id, node.path("name").asText(id)));
                if (models.size() >= MAX_MODELS) break;
            }
        }
        return models;
    }

    private List<DiscoveredModel> discoverOllama(String baseUrl) {
        if (baseUrl == null || baseUrl.isBlank()) baseUrl = "http://localhost:11434";
        String normalized = baseUrl.replaceAll("/+$", "");
        String url = normalized.endsWith("/api/tags") ? normalized : normalized + "/api/tags";
        JsonNode json = send(HttpRequest.newBuilder(URI.create(url))
                .header("Accept", "application/json").GET().timeout(READ_TIMEOUT).build(), "Ollama 返回错误");
        JsonNode data = json.has("models") ? json.get("models") : json;
        List<DiscoveredModel> models = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        if (data.isArray()) {
            for (JsonNode node : data) {
                String id = node.path("name").asText("").trim();
                if (id.isEmpty() || !seen.add(id)) continue;
                models.add(new DiscoveredModel(id, id));
                if (models.size() >= MAX_MODELS) break;
            }
        }
        return models;
    }

    private List<DiscoveredModel> discoverAnthropic(String baseUrl, String apiKey) {
        if (apiKey == null || apiKey.isBlank()) {
            throw new BusinessException(400, "未配置 Anthropic API Key，无法获取模型列表");
        }
        String base = (baseUrl == null || baseUrl.isBlank()) ? "https://api.anthropic.com" : baseUrl.trim();
        base = base.replaceAll("/+$", "");
        String modelsEndpoint = base.endsWith("/models") ? base
                : base.endsWith("/v1") ? base + "/models" : base + "/v1/models";
        List<DiscoveredModel> models = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        String afterId = null;
        for (int page = 0; page < 20 && models.size() < MAX_MODELS; page++) {
            String url = modelsEndpoint + "?limit=1000"
                    + (afterId == null ? "" : "&after_id=" + java.net.URLEncoder.encode(afterId, java.nio.charset.StandardCharsets.UTF_8));
            HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                    .header("Accept", "application/json")
                    .header("x-api-key", apiKey)
                    .header("anthropic-version", "2023-06-01")
                    .GET()
                    .timeout(READ_TIMEOUT)
                    .build();
            JsonNode json = send(request, "Anthropic 返回错误");
            JsonNode data = json.path("data");
            if (data.isArray()) {
                for (JsonNode node : data) {
                    String id = node.path("id").asText("").trim();
                    if (id.isEmpty() || !seen.add(id)) continue;
                    models.add(new DiscoveredModel(id, node.path("display_name").asText(id),
                            ModelCapabilities.anthropic(node)));
                    if (models.size() >= MAX_MODELS) break;
                }
            }
            if (!json.path("has_more").asBoolean(false)) break;
            String next = json.path("last_id").asText("");
            if (next.isBlank() || next.equals(afterId)) break;
            afterId = next;
        }
        return models;
    }

    private JsonNode send(HttpRequest request, String failurePrefix) {
        modelOutboundPolicy.assertAllowed(request.uri());
        HttpGet get = new HttpGet(request.uri());
        request.headers().map().forEach((name, values) ->
                values.forEach(value -> get.addHeader(name, value)));
        try {
            return modelOutboundPolicy.discoveryClient().execute(get, response -> {
                int status = response.getCode();
                if (status != 200) {
                    drain(response.getEntity());
                    throw new BusinessException(502, failurePrefix + ": HTTP " + status);
                }
                return objectMapper.readTree(readBounded(response.getEntity()));
            });
        } catch (BusinessException e) {
            throw e;
        } catch (IOException | IllegalArgumentException e) {
            log.warn("Model discovery request failed: {}", e.getMessage());
            throw new BusinessException(502, failurePrefix + ": 无法连接或响应格式无效");
        }
    }

    private byte[] readBounded(HttpEntity entity) throws IOException {
        if (entity == null) {
            return new byte[0];
        }
        try (InputStream input = entity.getContent()) {
            if (input == null) {
                return new byte[0];
            }
            try (ByteArrayOutputStream output = new ByteArrayOutputStream()) {
                byte[] buffer = new byte[8192];
                int total = 0;
                int read;
                while ((read = input.read(buffer)) >= 0) {
                    total += read;
                    if (total > MAX_RESPONSE_BYTES) throw new BusinessException(502, "模型列表响应过大");
                    output.write(buffer, 0, read);
                }
                return output.toByteArray();
            }
        } catch (BusinessException e) {
            throw e;
        } catch (IOException e) {
            throw new BusinessException(502, "读取模型列表失败");
        }
    }

    private void drain(HttpEntity entity) {
        if (entity == null) {
            return;
        }
        try (InputStream input = entity.getContent()) {
            if (input != null) input.readNBytes(4096);
        } catch (IOException ignored) {
            // Error bodies are never surfaced or logged: they may contain provider secrets.
        }
    }

    private String config(String key) {
        return systemConfigRepository.findByConfigKey(key).map(SystemConfig::getConfigValue)
                .filter(value -> !value.isBlank()).orElse(null);
    }

    private String decryptOrEmpty(String key) {
        String stored = config(key);
        if (stored == null) return "";
        try {
            return cryptoUtils.decrypt(stored);
        } catch (Exception ignored) {
            return "";
        }
    }
}
