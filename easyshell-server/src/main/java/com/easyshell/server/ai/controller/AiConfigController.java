package com.easyshell.server.ai.controller;

import com.easyshell.server.security.AuditUsers;
import com.easyshell.server.ai.config.AiConfigRefreshService;
import com.easyshell.server.ai.channel.ChannelMessageRouter;
import com.easyshell.server.ai.chat.BuiltinPrompt;
import com.easyshell.server.ai.config.PromptSettings;
import com.easyshell.server.ai.model.dto.AiConfigSaveRequest;
import com.easyshell.server.ai.model.dto.AiTestRequest;
import com.easyshell.server.ai.model.vo.AiConfigVO;
import com.easyshell.server.ai.model.vo.AiTestResult;
import com.easyshell.server.ai.service.ChatModelFactory;
import com.easyshell.server.ai.service.CopilotAuthService;
import com.easyshell.server.ai.service.ProviderModelDiscoveryService;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.common.result.R;
import com.easyshell.server.model.entity.SystemConfig;
import com.easyshell.server.repository.SystemConfigRepository;
import com.easyshell.server.service.AuditLogService;
import com.easyshell.server.service.SettingCatalog;
import com.easyshell.server.util.CryptoUtils;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.context.annotation.Lazy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import com.anthropic.models.messages.Model;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.anthropic.AnthropicChatModel;
import org.springframework.ai.anthropic.AnthropicChatOptions;
import org.springframework.ai.ollama.OllamaChatModel;
import org.springframework.ai.ollama.api.OllamaApi;
import org.springframework.ai.ollama.api.OllamaChatOptions;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

import java.time.Duration;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

@Slf4j
@RestController
@RequestMapping("/api/v1/ai/config")
public class AiConfigController {

    private final SystemConfigRepository systemConfigRepository;
    private final CryptoUtils cryptoUtils;
    private final ChatModelFactory chatModelFactory;
    private final AuditLogService auditLogService;
    private final AiConfigRefreshService aiConfigRefreshService;
    private final ObjectMapper objectMapper;
    private final ChannelMessageRouter channelMessageRouter;
    private final CopilotAuthService copilotAuthService;
    private final ProviderModelDiscoveryService modelDiscoveryService;
    private final com.easyshell.server.ai.service.ProviderConnectionService providerConnections;
    private final com.easyshell.server.ai.config.AiCredentialWriter credentialWriter;

    public AiConfigController(SystemConfigRepository systemConfigRepository,
                               CryptoUtils cryptoUtils,
                               ChatModelFactory chatModelFactory,
                               AuditLogService auditLogService,
                               AiConfigRefreshService aiConfigRefreshService,
                               ObjectMapper objectMapper,
                               ChannelMessageRouter channelMessageRouter,
                                @Lazy CopilotAuthService copilotAuthService,
                               ProviderModelDiscoveryService modelDiscoveryService,
                              com.easyshell.server.ai.service.ProviderConnectionService providerConnections,
                              com.easyshell.server.ai.config.AiCredentialWriter credentialWriter) {
        this.systemConfigRepository = systemConfigRepository;
        this.cryptoUtils = cryptoUtils;
        this.chatModelFactory = chatModelFactory;
        this.auditLogService = auditLogService;
        this.aiConfigRefreshService = aiConfigRefreshService;
        this.objectMapper = objectMapper;
        this.channelMessageRouter = channelMessageRouter;
        this.copilotAuthService = copilotAuthService;
        this.modelDiscoveryService = modelDiscoveryService;
        this.providerConnections = providerConnections;
        this.credentialWriter = credentialWriter;
    }

    private static final String MASKED_KEY_PATTERN = "***";
    private static final Set<String> CONFIG_KEYS = configKeys();

    private static Set<String> configKeys() {
        var keys = new HashSet<String>();
        for (var setting : SettingCatalog.definitions()) {
            if (setting.writeSurfaces().contains("AI_CONFIG")) keys.add(setting.key());
        }
        // The form also echoes these read-only fields for compatibility.
        keys.addAll(List.of("ai.anthropic.base-url", "ai.github-copilot.base-url",
                "ai.memory.embedding-api-key", "ai.memory.embedding-base-url", "ai.memory.sop-enabled"));
        return Set.copyOf(keys);
    }

    @GetMapping("/prompts")
    public R<List<BuiltinPrompt.Definition>> builtinPrompts() {
        return R.ok(BuiltinPrompt.catalog());
    }

    public enum PromptScope { PRIMARY_BASE, NOT_APPLIED }
    public record SavedPrompt(String key, PromptScope scope, String content) {}

    @GetMapping("/prompts/custom")
    public R<List<SavedPrompt>> savedPrompts() {
        var result = new java.util.ArrayList<SavedPrompt>();
        for (var row : systemConfigRepository.savedPromptSettings()) {
            String key = row.getConfigKey();
            String value = row.getConfigValue();
            if (value == null || value.isBlank()) continue;
            // Database collations can also return aliases of these settings.
            boolean primary = PromptSettings.activeBase(row);
            if (!primary && !PromptSettings.archived(key)) continue;
            result.add(new SavedPrompt(key, primary ? PromptScope.PRIMARY_BASE : PromptScope.NOT_APPLIED,
                    PromptSettings.display(row)));
        }
        return R.ok(result);
    }

    @GetMapping
    public R<AiConfigVO> getConfig() {
        var values = systemConfigRepository.valuesFor(CONFIG_KEYS);
        Map<String, AiConfigVO.ProviderConfigVO> providers = new LinkedHashMap<>();
        for (String provider : List.of("openai", "anthropic", "gemini", "ollama", "github-copilot")) {
            providers.put(provider, buildProviderConfig(provider, values));
        }

        AiConfigVO config = AiConfigVO.builder()
                .enabled(!"false".equalsIgnoreCase(values.get("ai.enabled")))
                .defaultProvider(values.get("ai.default.provider"))
                .providers(providers)
                .embedding(buildEmbeddingConfig(values))
                .orchestrator(AiConfigVO.OrchestratorConfigVO.builder()
                        .sopEnabled(enabledByDefault(values.get("ai.memory.sop-enabled")))
                        .memoryEnabled(enabledByDefault(values.get("ai.memory.enabled")))
                        .build())
                .channels(buildChannelConfigs(values))
                .build();

        return R.ok(config);
    }

    @PutMapping
    @org.springframework.transaction.annotation.Transactional
    public R<Void> saveConfig(@Valid @RequestBody AiConfigSaveRequest request,
                              Authentication auth, HttpServletRequest httpRequest) {
        Long userId = (Long) auth.getPrincipal();

        com.easyshell.server.ai.config.AiSettingsRequestPolicy.validate(request, systemConfigRepository);

        saveConfigValue("ai.enabled", String.valueOf(request.getEnabled()));
        if (request.getDefaultProvider() != null) {
            saveConfigValue("ai.default.provider", request.getDefaultProvider());
        }

        if (request.getProviders() != null) {
            request.getProviders().forEach((provider, config) -> {
                String prefix = "ai." + provider;

                if (config.getApiKey() != null && !config.getApiKey().equals(MASKED_KEY_PATTERN)) {
                    if (!SettingCatalog.readOnly(prefix + ".api-key")) {
                        if ("openai".equals(provider)) {
                            credentialWriter.writeOpenAiKey(config.getApiKey());
                        } else {
                            saveConfigValue(prefix + ".api-key", cryptoUtils.encrypt(config.getApiKey()));
                        }
                    }
                }
                if (config.getBaseUrl() != null
                        && !SettingCatalog.readOnly(prefix + ".base-url")) {
                    saveConfigValue(prefix + ".base-url", config.getBaseUrl());
                }
                if (config.getModel() != null) {
                    saveConfigValue(prefix + ".model", config.getModel());
                }
                String selectedModel = config.getModel() != null ? config.getModel() : getConfigValue(prefix + ".model");
                boolean samplingSupported = !provider.equals("github-copilot")
                        || !(ChatModelFactory.requiresResponsesApi(selectedModel) || ChatModelFactory.isCopilotReasoningModel(selectedModel));
                if (config.getTemperature() != null && samplingSupported) {
                    saveConfigValue(prefix + ".temperature", String.valueOf(config.getTemperature()));
                }
                if (config.getTopP() != null && samplingSupported) {
                    saveConfigValue(prefix + ".top-p", String.valueOf(config.getTopP()));
                }
                if (config.getMaxTokens() != null) {
                    saveConfigValue(prefix + ".max-tokens", String.valueOf(config.getMaxTokens()));
                }
            });
        }

        if (request.getEmbedding() != null) {
            var emb = request.getEmbedding();
            if (emb.getProvider() != null) {
                saveConfigValue("ai.memory.embedding-provider", emb.getProvider());
            }
            if (emb.getModel() != null) {
                saveConfigValue("ai.memory.embedding-model", emb.getModel());
            }
            // Dedicated embedding credentials are read-only: runtime uses provider credentials.
            if (emb.getBaseUrl() != null) {
                saveConfigValue("ai.memory.embedding-base-url", emb.getBaseUrl());
            }
        }

        if (request.getOrchestrator() != null) {
            var orch = request.getOrchestrator();
            if (orch.getSopEnabled() != null) {
                saveConfigValue("ai.memory.sop-enabled", String.valueOf(orch.getSopEnabled()));
            }
            if (orch.getMemoryEnabled() != null) {
                saveConfigValue("ai.memory.enabled", String.valueOf(orch.getMemoryEnabled()));
            }
        }

        if (request.getChannels() != null) {
            request.getChannels().forEach((channel, channelConfig) -> {
                String prefix = "ai.channel." + channel;
                if (channelConfig.getEnabled() != null) {
                    saveConfigValue(prefix + ".enabled", String.valueOf(channelConfig.getEnabled()));
                }
                if (channelConfig.getSettings() != null) {
                    channelConfig.getSettings().forEach((settingKey, settingValue) -> {
                        String configKey = prefix + "." + settingKey;
                        if (SettingCatalog.CHANNEL_SECRETS.contains(settingKey)
                                && settingValue != null && !settingValue.equals(MASKED_KEY_PATTERN)) {
                            saveConfigValue(configKey, cryptoUtils.encrypt(settingValue));
                        } else if (settingValue != null && !SettingCatalog.CHANNEL_SECRETS.contains(settingKey)) {
                            saveConfigValue(configKey, settingValue);
                        }
                    });
                }
            });
            // Refresh bot channels immediately after config change
            afterCommit(() -> request.getChannels().forEach((channel, channelConfig) -> {
                try {
                    channelMessageRouter.refreshChannel(channel);
                } catch (Exception e) {
                    log.warn("CHANNEL_REFRESH_FAILED channel={} type={}", channel, e.getClass().getSimpleName());
                }
            }));
        }

        afterCommit(aiConfigRefreshService::invalidateAllCaches);

        auditLogService.logSync(userId, AuditUsers.name(auth), "UPDATE_AI_CONFIG", "ai_config",
                null, "AI 配置更新", httpRequest.getRemoteAddr(), "success");

        return R.ok();
    }

    private void afterCommit(Runnable action) {
        if (org.springframework.transaction.support.TransactionSynchronizationManager.isSynchronizationActive()) {
            org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
                    new org.springframework.transaction.support.TransactionSynchronization() {
                        @Override public void afterCommit() { action.run(); }
                    });
        } else action.run();
    }

    @PostMapping("/test")
    public R<AiTestResult> testConnection(@Valid @RequestBody AiTestRequest request) {
        new com.easyshell.server.ai.service.AiCallAdmission(systemConfigRepository).requireEnabled();
        long startTime = System.currentTimeMillis();
        try {
            ChatModel chatModel = createTestModel(request);
            ChatResponse response = new com.easyshell.server.ai.service.AiCallAdmission(systemConfigRepository)
                    .guard(chatModel).call(new Prompt("Say hello in one short sentence."));
            long elapsed = System.currentTimeMillis() - startTime;

            String content = response.getResult().getOutput().getText();

            return R.ok(AiTestResult.builder()
                    .success(true)
                    .message("连接成功")
                    .responseTimeMs(elapsed)
                    .modelInfo(content)
                    .build());
        } catch (Exception e) {
            long elapsed = System.currentTimeMillis() - startTime;
            log.warn("AI connection test failed for provider {}: {}", request.getProvider(), e.getMessage());
            return R.ok(AiTestResult.builder()
                    .success(false)
                    .message("连接失败: " + e.getMessage())
                    .responseTimeMs(elapsed)
                    .modelInfo(null)
                    .build());
        }
    }

    @GetMapping("/models")
    public R<List<Map<String, Object>>> listModels(@RequestParam String provider) {
        try {
            return R.ok(modelDiscoveryService.listSaved(provider));
        } catch (BusinessException e) {
            return R.fail(e.getCode(), e.getMessage());
        } catch (Exception e) {
            log.warn("Failed to list models for provider {}: {}", provider, e.getMessage());
            return R.fail(502, "获取模型列表失败");
        }
    }

    private static final Set<String> READINESS_KEYS = Set.of(
            "ai.enabled", "ai.default.provider", "ai.memory.embedding-provider", "ai.memory.embedding-model",
            "ai.openai.model", "ai.anthropic.model", "ai.gemini.model", "ai.ollama.model", "ai.github-copilot.model",
            "ai.openai.api-key", "ai.anthropic.api-key", "ai.gemini.api-key", "ai.github-copilot.oauth-token");

    /** Value-free readiness facts for memory/SOP pages; never returns credentials. */
    @GetMapping("/readiness")
    public R<Map<String, Object>> readiness() {
        var values = systemConfigRepository.valuesFor(READINESS_KEYS);
        boolean aiEnabled = !"false".equalsIgnoreCase(values.get("ai.enabled"));
        String chatProvider = values.get("ai.default.provider");
        if (chatProvider == null || chatProvider.isBlank()) chatProvider = "openai";
        String chatModel = values.get("ai." + chatProvider + ".model");
        List<String> missing = new java.util.ArrayList<>();
        boolean chatReady;
        try {
            var connection = providerConnections.resolveRuntime(null, null);
            if (connection != null) {
                chatProvider = connection.connectionId();
                chatModel = connection.modelId();
                chatReady = true;
            } else {
                chatReady = credentialPresent(values, chatProvider);
            }
        } catch (BusinessException unavailable) {
            chatReady = false;
            missing.add("ai.model-defaults.chat");
        }
        if (!chatReady && missing.isEmpty()) missing.add("ai." + chatProvider + ".api-key");

        String embeddingProvider = values.get("ai.memory.embedding-provider");
        if (embeddingProvider == null || embeddingProvider.isBlank()) embeddingProvider = "openai";
        String embeddingModel = values.get("ai.memory.embedding-model");
        if (embeddingModel == null || embeddingModel.isBlank()) embeddingModel = "text-embedding-3-small";
        boolean embeddingReady;
        try {
            var connection = providerConnections.resolveEmbeddingRuntime(null, null);
            if (connection != null) {
                embeddingProvider = connection.connectionId();
                embeddingModel = connection.modelId();
                embeddingReady = true;
            } else {
                embeddingReady = switch (embeddingProvider) {
                    case "openai", "dashscope", "aliyun", "qwen" -> credentialPresent(values, "openai");
                    case "gemini" -> credentialPresent(values, "gemini");
                    case "ollama" -> true;
                    default -> false;
                };
            }
        } catch (BusinessException unavailable) {
            embeddingReady = false;
            missing.add("ai.model-defaults.embedding");
        }
        if (!embeddingReady && !"ollama".equals(embeddingProvider)) {
            missing.add("ai." + ("gemini".equals(embeddingProvider) ? "gemini" : "openai") + ".api-key");
        }
        Map<String, Object> facts = new LinkedHashMap<>();
        facts.put("aiEnabled", aiEnabled);
        facts.put("chatProvider", chatProvider);
        facts.put("chatModel", chatModel == null ? "" : chatModel);
        facts.put("chatReady", chatReady);
        facts.put("embeddingProvider", embeddingProvider);
        facts.put("embeddingModel", embeddingModel);
        facts.put("embeddingReady", embeddingReady);
        facts.put("sopReady", aiEnabled && chatReady && embeddingReady);
        facts.put("missing", List.copyOf(missing));
        return R.ok(facts);
    }

    private static boolean credentialPresent(Map<String, String> values, String provider) {
        if ("ollama".equals(provider)) return true;
        String key = "github-copilot".equals(provider) ? "ai.github-copilot.oauth-token" : "ai." + provider + ".api-key";
        return !values.getOrDefault(key, "").isBlank();
    }

    private static AiConfigVO.ProviderConfigVO buildProviderConfig(String provider, Map<String, String> values) {
        String prefix = "ai." + provider;
        return AiConfigVO.ProviderConfigVO.builder()
                .provider(provider)
                .apiKey(maskApiKey(values.get(prefix + ".api-key")))
                .baseUrl(values.get(prefix + ".base-url"))
                .model(values.get(prefix + ".model"))
                .temperature(numberOrNull(values.get(prefix + ".temperature"), Double::valueOf))
                .topP(numberOrNull(values.get(prefix + ".top-p"), Double::valueOf))
                .maxTokens(numberOrNull(values.get(prefix + ".max-tokens"), Integer::valueOf))
                .build();
    }

    private static AiConfigVO.EmbeddingConfigVO buildEmbeddingConfig(Map<String, String> values) {
        return AiConfigVO.EmbeddingConfigVO.builder()
                .provider(values.getOrDefault("ai.memory.embedding-provider", "openai"))
                .model(values.get("ai.memory.embedding-model"))
                .apiKey(maskApiKey(values.get("ai.memory.embedding-api-key")))
                .baseUrl(values.get("ai.memory.embedding-base-url"))
                .build();
    }

    private ChatModel createTestModel(AiTestRequest request) {
        var options = chatModelFactory.resolveOptions(request.getProvider(), null);
        if (request.getBaseUrl() != null) {
            String key = "ai." + request.getProvider() + ".base-url";
            SettingCatalog.validateDedicated(key, request.getBaseUrl(), getConfigValue(key));
        }
        String apiKey = resolveTestApiKey(request);

        return switch (request.getProvider()) {
            case "openai" -> {
                String baseUrl = testValue(request.getBaseUrl(), "ai.openai.base-url", "https://api.openai.com");
                String model = testValue(request.getModel(), "ai.openai.model", "gpt-4o");
                chatModelFactory.validateModelEndpoint(baseUrl);
                yield OpenAiChatModel.builder()
                        .options(OpenAiChatOptions.builder()
                                .apiKey(apiKey)
                                .baseUrl(ChatModelFactory.openAiCompatibleBaseUrl(baseUrl))
                                .model(model)
                                .temperature(options.temperature()).topP(options.topP()).maxTokens(options.maxTokens())
                                .timeout(Duration.ofSeconds(180))
                                .build())
                        .build();
            }
            case "anthropic" -> {
                String model = testValue(request.getModel(), "ai.anthropic.model", "claude-sonnet-4-20250514");
                String baseUrl = "https://api.anthropic.com";
                chatModelFactory.validateModelEndpoint(baseUrl);
                yield AnthropicChatModel.builder()
                        .options(AnthropicChatOptions.builder()
                                .apiKey(apiKey)
                                .baseUrl(baseUrl)
                                .model(Model.of(model))
                                .temperature(options.temperature()).topP(options.topP()).maxTokens(options.maxTokens())
                                .timeout(Duration.ofSeconds(180))
                                .build())
                        .build();
            }
            case "ollama" -> {
                String baseUrl = testValue(request.getBaseUrl(), "ai.ollama.base-url", "http://localhost:11434");
                String model = testValue(request.getModel(), "ai.ollama.model", "llama3");
                chatModelFactory.validateModelEndpoint(baseUrl);
                var api = OllamaApi.builder()
                        .baseUrl(baseUrl)
                        .restClientBuilder(chatModelFactory.modelRestClientBuilder())
                        .webClientBuilder(chatModelFactory.modelWebClientBuilder())
                        .build();
                yield OllamaChatModel.builder()
                        .ollamaApi(api)
                        .options(OllamaChatOptions.builder().model(model).temperature(options.temperature()).topP(options.topP()).numPredict(options.maxTokens()).build())
                        .build();
            }
            case "gemini" -> {
                String baseUrl = testValue(request.getBaseUrl(), "ai.gemini.base-url", "https://generativelanguage.googleapis.com/v1beta/openai/");
                String model = testValue(request.getModel(), "ai.gemini.model", "gemini-2.0-flash");
                chatModelFactory.validateModelEndpoint(baseUrl);
                yield OpenAiChatModel.builder()
                        .options(OpenAiChatOptions.builder()
                                .apiKey(apiKey)
                                .baseUrl(ChatModelFactory.openAiCompatibleBaseUrl(baseUrl))
                                .model(model)
                                .temperature(options.temperature()).topP(options.topP()).maxTokens(options.maxTokens())
                                .timeout(Duration.ofSeconds(180))
                                .build())
                        .build();
            }
            case "github-copilot" -> {
                String bearerToken = copilotAuthService.getCopilotBearerToken();
                String baseUrl = copilotAuthService.getCopilotApiBaseUrl();
                String model = testValue(request.getModel(), "ai.github-copilot.model", "gpt-4o");
                chatModelFactory.validateModelEndpoint(baseUrl);
                if (ChatModelFactory.requiresResponsesApi(model)) {
                    yield new com.easyshell.server.ai.service.CopilotResponsesChatModel(baseUrl, bearerToken, model, options.maxTokens());
                }
                var copilotHeaders = new LinkedHashMap<String, String>();
                copilotHeaders.put("Editor-Version", "vscode/1.80.1");
                copilotHeaders.put("Editor-Plugin-Version", "copilot.vim/1.16.0");
                copilotHeaders.put("Copilot-Integration-Id", "vscode-chat");
                copilotHeaders.put("User-Agent", "EasyShell/1.2.0");
                yield OpenAiChatModel.builder()
                        .options(ChatModelFactory.copilotOptions(model, options).mutate()
                                .apiKey(bearerToken)
                                .baseUrl(baseUrl)
                                .customHeaders(copilotHeaders)
                                .timeout(Duration.ofSeconds(180))
                                .build())
                        .build();
            }
            default -> throw new IllegalArgumentException("不支持的 Provider: " + request.getProvider());
        };
    }

    private String resolveTestApiKey(AiTestRequest request) {
        if (request.getApiKey() != null && !request.getApiKey().isBlank()
                && !request.getApiKey().equals(MASKED_KEY_PATTERN)) {
            return request.getApiKey();
        }
        String prefix = "ai." + request.getProvider();
        String encrypted = getConfigValue(prefix + ".api-key");
        if (encrypted == null || encrypted.isBlank()) {
            return "";
        }
        try {
            return cryptoUtils.decrypt(encrypted);
        } catch (Exception e) {
            return "";
        }
    }

    private String testValue(String override, String key, String fallback) {
        return override != null && !override.isBlank() ? override : chatModelFactory.getConfigValue(key, fallback);
    }

    private static Map<String, AiConfigVO.ChannelConfigVO> buildChannelConfigs(Map<String, String> values) {
        Map<String, AiConfigVO.ChannelConfigVO> channels = new LinkedHashMap<>();
        SettingCatalog.CHANNEL_KEYS.forEach((channel, keys) -> {
            String prefix = "ai.channel." + channel;
            boolean channelEnabled = "true".equals(values.get(prefix + ".enabled"));
            Map<String, String> settings = new LinkedHashMap<>();
            for (String key : keys) {
                String value = values.getOrDefault(prefix + "." + key, "");
                settings.put(key, SettingCatalog.CHANNEL_SECRETS.contains(key) && !value.isBlank()
                        ? MASKED_KEY_PATTERN : value);
            }
            channels.put(channel, AiConfigVO.ChannelConfigVO.builder()
                    .channel(channel)
                    .enabled(channelEnabled)
                    .settings(settings)
                    .build());
        });
        return channels;
    }

    private static String maskApiKey(String encryptedValue) {
        return encryptedValue == null || encryptedValue.isBlank() ? "" : MASKED_KEY_PATTERN;
    }

    private String getConfigValue(String key) {
        return systemConfigRepository.findByConfigKey(key)
                .map(SystemConfig::getConfigValue)
                .orElse(null);
    }

    private static <T extends Number> T numberOrNull(String value, Function<String, T> parse) {
        if (value == null || value.isBlank()) return null;
        try {
            return parse.apply(value);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static boolean enabledByDefault(String value) {
        return value == null || value.isBlank() || "true".equalsIgnoreCase(value) || "1".equals(value);
    }

    private void saveConfigValue(String key, String value) {
        if (SettingCatalog.readOnly(key)) return;
        SystemConfig config = systemConfigRepository.findByConfigKey(key).orElse(null);
        if (config != null) {
            config.setConfigValue(value);
        } else {
            config = new SystemConfig();
            config.setConfigKey(key);
            config.setConfigValue(value);
            config.setConfigGroup("ai");
        }
        systemConfigRepository.save(config);
    }
}
