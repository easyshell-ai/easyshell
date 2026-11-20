package com.easyshell.server.ai.controller;

import com.easyshell.server.security.AuditUsers;
import com.easyshell.server.ai.config.AiConfigRefreshService;
import com.easyshell.server.ai.channel.ChannelMessageRouter;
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
import com.easyshell.server.util.CryptoUtils;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.context.annotation.Lazy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.openai.api.OpenAiApi;
import org.springframework.ai.anthropic.AnthropicChatModel;
import org.springframework.ai.anthropic.AnthropicChatOptions;
import org.springframework.ai.anthropic.api.AnthropicApi;
import org.springframework.ai.ollama.OllamaChatModel;
import org.springframework.ai.ollama.api.OllamaApi;
import org.springframework.ai.ollama.api.OllamaChatOptions;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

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
    private static final Set<String> CHANNEL_SENSITIVE_KEYS = Set.of(
            "bot-token", "webhook-url", "secret", "client-id", "client-secret", "app-id", "app-secret"
    );
    private static final Map<String, List<String>> CHANNEL_SETTINGS_KEYS = Map.of(
            "telegram", List.of("bot-token", "allowed-chat-ids"),
            "discord", List.of("bot-token", "guild-id", "allowed-channel-ids"),
            "dingtalk", List.of("mode", "webhook-url", "secret", "client-id", "client-secret", "push-targets"),
            "feishu", List.of("mode", "webhook-url", "secret", "app-id", "app-secret", "push-targets"),
            "slack", List.of("webhook-url", "bot-token"),
            "wechat-work", List.of("webhook-url")
    );

    @GetMapping
    public R<AiConfigVO> getConfig() {
        Map<String, AiConfigVO.ProviderConfigVO> providers = new LinkedHashMap<>();

        providers.put("openai", buildProviderConfig("openai", true));
        providers.put("anthropic", buildProviderConfig("anthropic", true));
        providers.put("gemini", buildProviderConfig("gemini", true));
        providers.put("ollama", buildProviderConfig("ollama", false));
        providers.put("github-copilot", buildProviderConfig("github-copilot", false));

        AiConfigVO config = AiConfigVO.builder()
                .enabled("true".equals(getConfigValue("ai.enabled")))
                .defaultProvider(getConfigValue("ai.default.provider"))
                .providers(providers)
                .embedding(buildEmbeddingConfig())
                .orchestrator(buildOrchestratorConfig())
                .channelContext(buildChannelContextConfig())
                .channels(buildChannelConfigs())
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
                    if (!com.easyshell.server.service.SettingCatalog.readOnly(prefix + ".api-key")) {
                        if ("openai".equals(provider)) {
                            credentialWriter.writeOpenAiKey(config.getApiKey());
                        } else {
                            saveConfigValue(prefix + ".api-key", cryptoUtils.encrypt(config.getApiKey()));
                        }
                    }
                }
                if (config.getBaseUrl() != null
                        && !com.easyshell.server.service.SettingCatalog.readOnly(prefix + ".base-url")) {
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
            if (orch.getMaxConsecutiveErrors() != null) {
                saveConfigValue("ai.orchestrator.max-consecutive-errors", String.valueOf(orch.getMaxConsecutiveErrors()));
            }
            if (orch.getSopEnabled() != null) {
                saveConfigValue("ai.memory.sop-enabled", String.valueOf(orch.getSopEnabled()));
            }
            if (orch.getMemoryEnabled() != null) {
                saveConfigValue("ai.memory.enabled", String.valueOf(orch.getMemoryEnabled()));
            }
            if (orch.getSystemPromptOverride() != null) {
                saveConfigValue("ai.orchestrator.system-prompt-override", orch.getSystemPromptOverride());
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
                        if (CHANNEL_SENSITIVE_KEYS.contains(settingKey)
                                && settingValue != null && !settingValue.equals(MASKED_KEY_PATTERN)) {
                            saveConfigValue(configKey, cryptoUtils.encrypt(settingValue));
                        } else if (settingValue != null && !CHANNEL_SENSITIVE_KEYS.contains(settingKey)) {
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
                    log.warn("Failed to refresh channel {}: {}", channel, e.getMessage());
                }
            }));
        }

        // Save channel context settings
        if (request.getChannelContext() != null) {
            var ctx = request.getChannelContext();
            if (ctx.getContextMode() != null) {
                saveConfigValue("ai.channel.context-mode", ctx.getContextMode());
            }
            if (ctx.getSessionTimeout() != null) {
                saveConfigValue("ai.channel.session-timeout", String.valueOf(ctx.getSessionTimeout()));
            }
            if (ctx.getDefaultProvider() != null) {
                saveConfigValue("ai.channel.default-provider", ctx.getDefaultProvider());
            }
            if (ctx.getDefaultModel() != null) {
                saveConfigValue("ai.channel.default-model", ctx.getDefaultModel());
            }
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

    /** Value-free readiness facts for memory/SOP pages; never returns credentials. */
    @GetMapping("/readiness")
    public R<Map<String, Object>> readiness() {
        boolean aiEnabled = "true".equals(getConfigValue("ai.enabled"));
        String chatProvider = getConfigValue("ai.default.provider");
        if (chatProvider == null || chatProvider.isBlank()) chatProvider = "openai";
        String chatModel = getConfigValue("ai." + chatProvider + ".model");
        List<String> missing = new java.util.ArrayList<>();
        boolean chatReady;
        try {
            var connection = providerConnections.resolveRuntime(null, null);
            if (connection != null) {
                chatProvider = connection.connectionId();
                chatModel = connection.modelId();
                chatReady = true;
            } else {
                chatReady = credentialPresent(chatProvider);
            }
        } catch (BusinessException unavailable) {
            chatReady = false;
            missing.add("ai.model-defaults.chat");
        }
        if (!chatReady && missing.isEmpty()) missing.add("ai." + chatProvider + ".api-key");

        String embeddingProvider = getConfigValue("ai.memory.embedding-provider");
        if (embeddingProvider == null || embeddingProvider.isBlank()) embeddingProvider = "openai";
        String embeddingModel = getConfigValue("ai.memory.embedding-model");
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
                    case "openai", "dashscope", "aliyun", "qwen" -> credentialPresent("openai");
                    case "gemini" -> credentialPresent("gemini");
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

    private boolean credentialPresent(String provider) {
        if ("ollama".equals(provider)) return true;
        if ("github-copilot".equals(provider)) {
            String token = getConfigValue("ai.github-copilot.oauth-token");
            return token != null && !token.isBlank();
        }
        String key = getConfigValue("ai." + provider + ".api-key");
        return key != null && !key.isBlank();
    }

    private AiConfigVO.ProviderConfigVO buildProviderConfig(String provider, boolean hasApiKey) {
        String prefix = "ai." + provider;
        return AiConfigVO.ProviderConfigVO.builder()
                .provider(provider)
                .apiKey(hasApiKey ? maskApiKey(getConfigValue(prefix + ".api-key")) : "")
                .baseUrl(getConfigValue(prefix + ".base-url"))
                .model(getConfigValue(prefix + ".model"))
                .temperature(getDoubleConfigValue(prefix + ".temperature", null))
                .topP(getDoubleConfigValue(prefix + ".top-p", null))
                .maxTokens(getIntConfigValueOrNull(prefix + ".max-tokens"))
                .build();
    }

    private AiConfigVO.EmbeddingConfigVO buildEmbeddingConfig() {
        String provider = getConfigValue("ai.memory.embedding-provider");
        return AiConfigVO.EmbeddingConfigVO.builder()
                .provider(provider != null ? provider : "openai")
                .model(getConfigValue("ai.memory.embedding-model"))
                .apiKey(getConfigValue("ai.memory.embedding-api-key") == null
                        || getConfigValue("ai.memory.embedding-api-key").isBlank() ? "" : "***")
                .baseUrl(getConfigValue("ai.memory.embedding-base-url"))
                .build();
    }

    private AiConfigVO.OrchestratorConfigVO buildOrchestratorConfig() {
        return AiConfigVO.OrchestratorConfigVO.builder()
                .maxConsecutiveErrors(getIntConfigValue("ai.orchestrator.max-consecutive-errors", 3))
                .sopEnabled(getBooleanConfigValue("ai.memory.sop-enabled", true))
                .memoryEnabled(getBooleanConfigValue("ai.memory.enabled", true))
                .systemPromptOverride(getConfigValue("ai.orchestrator.system-prompt-override"))
                .build();
    }

    private ChatModel createTestModel(AiTestRequest request) {
        var options = chatModelFactory.resolveOptions(request.getProvider(), null);
        if (request.getBaseUrl() != null) {
            String key = "ai." + request.getProvider() + ".base-url";
            com.easyshell.server.service.SettingCatalog.validateDedicated(key, request.getBaseUrl(), getConfigValue(key));
        }
        String apiKey = resolveTestApiKey(request);

        return switch (request.getProvider()) {
            case "openai" -> {
                String baseUrl = testValue(request.getBaseUrl(), "ai.openai.base-url", "https://api.openai.com");
                String model = testValue(request.getModel(), "ai.openai.model", "gpt-4o");
                chatModelFactory.validateModelEndpoint(baseUrl);
                var api = OpenAiApi.builder()
                        .apiKey(apiKey)
                        .baseUrl(baseUrl)
                        .restClientBuilder(chatModelFactory.modelRestClientBuilder())
                        .webClientBuilder(chatModelFactory.modelWebClientBuilder())
                        .build();
                yield OpenAiChatModel.builder()
                        .openAiApi(api)
                        .defaultOptions(OpenAiChatOptions.builder().model(model).temperature(options.temperature()).topP(options.topP()).maxTokens(options.maxTokens()).build())
                        .build();
            }
            case "anthropic" -> {
                String model = testValue(request.getModel(), "ai.anthropic.model", "claude-sonnet-4-20250514");
                String baseUrl = AnthropicApi.DEFAULT_BASE_URL;
                chatModelFactory.validateModelEndpoint(baseUrl);
                var api = AnthropicApi.builder()
                        .apiKey(apiKey)
                        .baseUrl(baseUrl)
                        .restClientBuilder(chatModelFactory.modelRestClientBuilder())
                        .webClientBuilder(chatModelFactory.modelWebClientBuilder())
                        .build();
                yield AnthropicChatModel.builder()
                        .anthropicApi(api)
                        .defaultOptions(AnthropicChatOptions.builder().model(model).temperature(options.temperature()).topP(options.topP()).maxTokens(options.maxTokens()).build())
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
                        .defaultOptions(OllamaChatOptions.builder().model(model).temperature(options.temperature()).topP(options.topP()).numPredict(options.maxTokens()).build())
                        .build();
            }
            case "gemini" -> {
                String baseUrl = testValue(request.getBaseUrl(), "ai.gemini.base-url", "https://generativelanguage.googleapis.com/v1beta/openai/");
                String model = testValue(request.getModel(), "ai.gemini.model", "gemini-2.0-flash");
                chatModelFactory.validateModelEndpoint(baseUrl);
                var api = OpenAiApi.builder()
                        .apiKey(apiKey)
                        .baseUrl(baseUrl)
                        .restClientBuilder(chatModelFactory.modelRestClientBuilder())
                        .webClientBuilder(chatModelFactory.modelWebClientBuilder())
                        .build();
                yield OpenAiChatModel.builder()
                        .openAiApi(api)
                        .defaultOptions(OpenAiChatOptions.builder().model(model).temperature(options.temperature()).topP(options.topP()).maxTokens(options.maxTokens()).build())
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
                var copilotHeaders = new LinkedMultiValueMap<String, String>();
                copilotHeaders.add("Editor-Version", "vscode/1.80.1");
                copilotHeaders.add("Editor-Plugin-Version", "copilot.vim/1.16.0");
                copilotHeaders.add("Copilot-Integration-Id", "vscode-chat");
                copilotHeaders.add("User-Agent", "EasyShell/1.2.0");
                var api = OpenAiApi.builder()
                        .apiKey(bearerToken)
                        .baseUrl(baseUrl)
                        .completionsPath("/chat/completions")
                        .headers(copilotHeaders)
                        .restClientBuilder(chatModelFactory.modelRestClientBuilder())
                        .webClientBuilder(chatModelFactory.modelWebClientBuilder())
                        .build();
                yield OpenAiChatModel.builder()
                        .openAiApi(api)
                        .defaultOptions(ChatModelFactory.copilotOptions(model, options))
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

    private Map<String, AiConfigVO.ChannelConfigVO> buildChannelConfigs() {
        Map<String, AiConfigVO.ChannelConfigVO> channels = new LinkedHashMap<>();
        CHANNEL_SETTINGS_KEYS.forEach((channel, keys) -> {
            String prefix = "ai.channel." + channel;
            boolean channelEnabled = "true".equals(getConfigValue(prefix + ".enabled"));
            Map<String, String> settings = new LinkedHashMap<>();
            for (String key : keys) {
                String value = getConfigValue(prefix + "." + key);
                if (CHANNEL_SENSITIVE_KEYS.contains(key) && value != null && !value.isBlank()) {
                    settings.put(key, maskApiKey(value));
                } else {
                    settings.put(key, value != null ? value : "");
                }
            }
            channels.put(channel, AiConfigVO.ChannelConfigVO.builder()
                    .channel(channel)
                    .enabled(channelEnabled)
                    .settings(settings)
                    .build());
        });
        return channels;
    }

    private AiConfigVO.ChannelContextVO buildChannelContextConfig() {
        return AiConfigVO.ChannelContextVO.builder()
                .contextMode(getConfigValue("ai.channel.context-mode") != null ? getConfigValue("ai.channel.context-mode") : "persistent")
                .sessionTimeout(getIntConfigValue("ai.channel.session-timeout", 30))
                .defaultProvider(getConfigValue("ai.channel.default-provider") != null ? getConfigValue("ai.channel.default-provider") : "")
                .defaultModel(getConfigValue("ai.channel.default-model") != null ? getConfigValue("ai.channel.default-model") : "")
                .build();
    }

    private String maskApiKey(String encryptedValue) {
        if (encryptedValue == null || encryptedValue.isBlank()) {
            return "";
        }
        return "***";
    }

    private String getConfigValue(String key) {
        return systemConfigRepository.findByConfigKey(key)
                .map(SystemConfig::getConfigValue)
                .orElse(null);
    }

    private int getIntConfigValue(String key, int defaultValue) {
        String value = getConfigValue(key);
        if (value == null || value.isBlank()) return defaultValue;
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException e) {
            return defaultValue;
        }
    }

    private Integer getIntConfigValueOrNull(String key) {
        String value = getConfigValue(key);
        if (value == null || value.isBlank()) return null;
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private Double getDoubleConfigValue(String key, Double defaultValue) {
        String value = getConfigValue(key);
        if (value == null || value.isBlank()) return defaultValue;
        try {
            return Double.parseDouble(value);
        } catch (NumberFormatException e) {
            return defaultValue;
        }
    }

    private boolean getBooleanConfigValue(String key, boolean defaultValue) {
        String value = getConfigValue(key);
        if (value == null || value.isBlank()) return defaultValue;
        return "true".equalsIgnoreCase(value) || "1".equals(value);
    }

    private void saveConfigValue(String key, String value) {
        if (com.easyshell.server.service.SettingCatalog.readOnly(key)) return;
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
