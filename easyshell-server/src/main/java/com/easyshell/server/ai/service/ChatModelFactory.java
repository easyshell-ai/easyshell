package com.easyshell.server.ai.service;

import com.easyshell.server.ai.config.AgenticConfigService;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.entity.SystemConfig;
import com.easyshell.server.repository.SystemConfigRepository;
import com.easyshell.server.util.CryptoUtils;
import org.springframework.context.annotation.Lazy;
import lombok.extern.slf4j.Slf4j;
import com.anthropic.models.messages.Model;
import org.springframework.ai.anthropic.AnthropicChatModel;
import org.springframework.ai.anthropic.AnthropicChatOptions;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.ollama.OllamaChatModel;
import org.springframework.ai.ollama.api.OllamaApi;
import org.springframework.ai.ollama.api.OllamaChatOptions;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;
import org.springframework.web.reactive.function.client.WebClient;

import java.net.InetAddress;
import java.net.URI;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
@Slf4j
@Service
public class ChatModelFactory {

    /** Matches the previous RestClient read timeout for long model calls. */
    private static final Duration MODEL_TIMEOUT = Duration.ofSeconds(180);
    private static final int COPILOT_REASONING_DEFAULT_TOKENS = 16384;
    public static final Duration OPERATIONS_MODEL_IDLE_TIMEOUT = MODEL_TIMEOUT;
    public static final Duration OPERATIONS_MODEL_DEADLINE = MODEL_TIMEOUT.multipliedBy(2);

    private final SystemConfigRepository systemConfigRepository;
    private final CryptoUtils cryptoUtils;
    private final AgenticConfigService agenticConfigService;
    private final CopilotAuthService copilotAuthService;
    private final ProviderConnectionService providerConnections;
    private final ModelOutboundPolicy modelOutboundPolicy;

    @org.springframework.beans.factory.annotation.Autowired
    public ChatModelFactory(SystemConfigRepository systemConfigRepository,
                            CryptoUtils cryptoUtils,
                            AgenticConfigService agenticConfigService,
                            @Lazy CopilotAuthService copilotAuthService,
                            ProviderConnectionService providerConnections,
                            ModelOutboundPolicy modelOutboundPolicy) {
        this.systemConfigRepository = systemConfigRepository;
        this.cryptoUtils = cryptoUtils;
        this.agenticConfigService = agenticConfigService;
        this.copilotAuthService = copilotAuthService;
        this.providerConnections = providerConnections;
        this.modelOutboundPolicy = modelOutboundPolicy == null
                ? new ModelOutboundPolicy(() -> "", InetAddress::getAllByName, null)
                : modelOutboundPolicy;
    }

    /** Compatibility constructor for isolated tests and legacy tooling. */
    public ChatModelFactory(SystemConfigRepository systemConfigRepository,
                            CryptoUtils cryptoUtils,
                            AgenticConfigService agenticConfigService,
                            @Lazy CopilotAuthService copilotAuthService) {
        this(systemConfigRepository, cryptoUtils, agenticConfigService, copilotAuthService, null, null);
    }

    private final Map<String, ChatModel> modelCache = new ConcurrentHashMap<>();
    private final Map<String, ResolvedModel> resolvedModelCache = new ConcurrentHashMap<>();

    /** Identity captured when the model is constructed, never inferred from a terminal response. */
    public record ResolvedModel(ChatModel chatModel, String provider, String model, ModelCapabilities capabilities) {
        public ResolvedModel(ChatModel chatModel, String provider, String model) {
            this(chatModel, provider, model, ModelCapabilities.UNKNOWN);
        }
        public ResolvedModel(ChatModel chatModel, String provider, String model, int maxTools) {
            this(chatModel, provider, model, ModelCapabilities.UNKNOWN.restrictedBy(maxTools, null, null, null));
        }
    }

    /** Admission checks local metadata without constructing a provider client. */
    public Integer maxTools(@Nullable String provider, @Nullable String modelOverride) {
        var connection = providerConnections == null ? null : providerConnections.resolveRuntime(provider, modelOverride);
        return connection == null ? null : connection.capabilities().maxTools();
    }

    public ResolvedModel resolveModel(@Nullable String provider, @Nullable String modelOverride) {
        ProviderConnectionService.Runtime connection = providerConnections == null ? null : providerConnections.resolveRuntime(provider, modelOverride);
        if (connection != null) {
            // Only cache the client. A catalog refresh can change limits without rotating the connection.
            var capabilities = connection.capabilities();
            if ("GITHUB_COPILOT".equals(connection.protocol()) && requiresResponsesApi(connection.modelId())) {
                capabilities = CopilotResponsesChatModel.transportCapabilities(capabilities);
            }
            return new ResolvedModel(connectionModel(connection, null), connection.connectionId(),
                    connection.modelId(), capabilities);
        }
        String effectiveProvider = provider == null || provider.isBlank() || "default".equals(provider)
                ? getConfigValue("ai.default.provider", "openai") : provider;
        String effectiveModel = modelOverride == null || modelOverride.isBlank()
                ? getConfigValue("ai." + effectiveProvider + ".model", defaultModel(effectiveProvider)) : modelOverride;
        String key = effectiveProvider + ":" + effectiveModel;
        if ("github-copilot".equals(effectiveProvider)) {
            return resolvedModel(effectiveProvider, effectiveModel);
        }
        return resolvedModelCache.computeIfAbsent(key, ignored -> resolvedModel(effectiveProvider, effectiveModel));
    }

    private ResolvedModel resolvedModel(String provider, String requestedModel) {
        ChatModel instance = getChatModel(provider, requestedModel);
        var defaults = instance.getDefaultOptions();
        String selectedModel = defaults != null && defaults.getModel() != null && !defaults.getModel().isBlank()
                ? defaults.getModel() : requestedModel;
        var capabilities = "github-copilot".equals(provider) && requiresResponsesApi(selectedModel)
                ? CopilotResponsesChatModel.transportCapabilities(ModelCapabilities.UNKNOWN) : ModelCapabilities.UNKNOWN;
        int window = agenticConfigService == null ? -1 : agenticConfigService.getInt("ai." + provider + ".context-window", -1);
        if (window > 0) capabilities = capabilities.restrictedBy(null, window, null, null);
        return new ResolvedModel(instance, provider, selectedModel, capabilities);
    }

    private static String defaultModel(String provider) {
        return switch (provider) {
            case "openai" -> "gpt-4o";
            case "anthropic" -> "claude-sonnet-4-20250514";
            case "ollama" -> "llama3";
            case "gemini" -> "gemini-2.0-flash";
            case "github-copilot" -> "gpt-4o";
            default -> throw new BusinessException(400, "Unsupported AI provider");
        };
    }

    public int getContextWindowSize(String provider) {
        return getContextWindowSize(provider, null);
    }

    /** A non-positive result means no window was declared for this selection. */
    public int getContextWindowSize(String provider, String model) {
        var connection = providerConnections == null ? null : providerConnections.resolveRuntime(provider, model);
        if (connection != null) return connection.contextWindow() == null ? -1 : connection.contextWindow();
        if (provider == null || provider.isBlank() || "default".equals(provider)) {
            provider = getConfigValue("ai.default.provider", "openai");
        }
        String configKey = "ai." + provider + ".context-window";
        return agenticConfigService.getInt(configKey, -1);
    }

    public ChatModel getChatModel(@Nullable String provider) {
        return getChatModel(provider, null);
    }

    public ChatModel getChatModel(@Nullable String provider, @Nullable String modelOverride) {
        return getChatModel(provider, modelOverride, null);
    }

    /**
     * Resolve a model with an optional temperature override for workflow LLM nodes.
     *
     * <p>A null temperature preserves existing caching behavior. Otherwise cache by
     * provider, model, and temperature so one node cannot change another node's
     * defaults. GitHub Copilot reasoning and Responses models do not accept temperature;
     * keep their model-aware defaults.</p>
     */
    public ChatModel getChatModel(@Nullable String provider, @Nullable String modelOverride,
                                  @Nullable Double temperature) {
        ProviderConnectionService.Runtime connection = providerConnections == null ? null : providerConnections.resolveRuntime(provider, modelOverride);
        if (connection != null) return connectionModel(connection, temperature);
        if (provider == null || provider.isBlank() || "default".equals(provider)) {
            provider = getConfigValue("ai.default.provider", "openai");
        }
        // GitHub Copilot tokens are short-lived (~30min) — never cache the model
        if ("github-copilot".equals(provider)) {
            return createChatModel(provider, modelOverride, temperature);
        }
        if (temperature == null) {
            String cacheKey = modelOverride != null ? provider + ":" + modelOverride : provider;
            final String resolvedProvider = provider;
            return modelCache.computeIfAbsent(cacheKey, k -> createChatModel(resolvedProvider, modelOverride));
        }
        String cacheKey = provider + ":" + (modelOverride == null ? "" : modelOverride)
                + ":temperature=" + temperature;
        final String resolvedProvider = provider;
        return modelCache.computeIfAbsent(cacheKey,
                k -> createChatModel(resolvedProvider, modelOverride, temperature));
    }

    public void invalidateCache() {
        modelCache.clear();
        resolvedModelCache.clear();
        log.info("AI model cache invalidated");
    }

    private ChatModel createChatModel(String provider, @Nullable String modelOverride) {
        return createChatModel(provider, modelOverride, null);
    }

    private ChatModel createChatModel(String provider, @Nullable String modelOverride,
                                      @Nullable Double temperature) {
        return new AiCallAdmission(systemConfigRepository).guard(switch (provider) {
            case "openai" -> createOpenAiModel(modelOverride, temperature);
            case "anthropic" -> createAnthropicModel(modelOverride, temperature);
            case "ollama" -> createOllamaModel(modelOverride, temperature);
            case "gemini" -> createGeminiModel(modelOverride, temperature);
            case "github-copilot" -> createGithubCopilotModel(modelOverride, resolveOptions(provider, temperature));
            default -> throw new BusinessException(400, "不支持的 AI Provider: " + provider);
        });
    }

    private ChatModel connectionModel(ProviderConnectionService.Runtime connection, @Nullable Double temperature) {
        if ("GITHUB_COPILOT".equals(connection.protocol())) return createConnectionChatModel(connection, temperature);
        String key = "conn:" + connection.connectionId() + ":rev:" + connection.revision() + ":"
                + connection.modelId() + ":t=" + temperature + ":p=" + connection.temperature()
                + ":" + connection.topP() + ":" + connection.maxTokens();
        return modelCache.computeIfAbsent(key, ignored -> createConnectionChatModel(connection, temperature));
    }

    private ChatModel createConnectionChatModel(ProviderConnectionService.Runtime connection,
                                                @Nullable Double temperature) {
        if ("GITHUB_COPILOT".equals(connection.protocol())) {
            var options = copilotConnectionOptions(connection, temperature);
            return new AiCallAdmission(systemConfigRepository).guard(
                    createGithubCopilotModel(connection.modelId(), options));
        }
        double resolvedTemperature = temperature != null ? temperature
                : connection.temperature() != null ? connection.temperature() : 0.7;
        Double topP = connection.topP();
        Integer maxTokens = connection.maxTokens();
        if ("ANTHROPIC_MESSAGES".equals(connection.protocol())) {
            resolvedTemperature = Math.min(1.0, Math.max(0.0, resolvedTemperature));
            String baseUrl = connection.baseUrl() == null || connection.baseUrl().isBlank()
                    ? "https://api.anthropic.com" : connection.baseUrl();
            modelOutboundPolicy.assertAllowed(baseUrl);
            return new AiCallAdmission(systemConfigRepository).guard(
                    AnthropicChatModel.builder()
                            .options(AnthropicChatOptions.builder()
                                    .apiKey(connection.apiKey().isBlank() ? "not-needed" : connection.apiKey())
                                    .baseUrl(baseUrl)
                                    .model(Model.of(connection.modelId()))
                                    .temperature(resolvedTemperature).topP(topP).maxTokens(maxTokens)
                                    .maxRetries(0).timeout(MODEL_TIMEOUT)
                                    .build())
                            .build());
        }
        if ("OLLAMA".equals(connection.protocol())) {
            String baseUrl = connection.baseUrl() == null || connection.baseUrl().isBlank()
                    ? "http://localhost:11434" : connection.baseUrl();
            modelOutboundPolicy.assertAllowed(baseUrl);
            return new AiCallAdmission(systemConfigRepository).guard(
                    OllamaChatModel.builder()
                            .ollamaApi(OllamaApi.builder()
                                    .baseUrl(baseUrl)
                                    .restClientBuilder(restClientWithTimeout())
                                    .webClientBuilder(modelOutboundPolicy.webClientBuilder())
                                    .build())
                            .options(OllamaChatOptions.builder()
                                    .model(connection.modelId())
                                    .temperature(resolvedTemperature).topP(topP).numPredict(maxTokens)
                                    .build())
                            .build());
        }
        String defaultBase = "GEMINI_COMPATIBLE".equals(connection.protocol())
                ? "https://generativelanguage.googleapis.com/v1beta/openai/"
                : "https://api.openai.com";
        String baseUrl = connection.baseUrl() == null || connection.baseUrl().isBlank()
                ? defaultBase : connection.baseUrl();
        modelOutboundPolicy.assertAllowed(baseUrl);
        return new AiCallAdmission(systemConfigRepository).guard(
                OpenAiChatModel.builder()
                        .options(OpenAiChatOptions.builder()
                                .apiKey(connection.apiKey().isBlank() ? "not-needed" : connection.apiKey())
                                .baseUrl(openAiCompatibleBaseUrl(baseUrl))
                                .model(connection.modelId())
                                .temperature(resolvedTemperature).topP(topP).maxTokens(maxTokens)
                                .maxRetries(0).timeout(MODEL_TIMEOUT)
                                .build())
                        .build());
    }

    /** Default temperature is 0.7, consistent with the existing provider defaults. */
    private static double temperatureOr(Double temperature) {
        return temperature == null || !Double.isFinite(temperature) ? 0.7 : temperature;
    }

    private OpenAiChatModel createOpenAiModel(@Nullable String modelOverride, @Nullable Double temperature) {
        var options = resolveOptions("openai", temperature);
        String apiKey = decryptConfig("ai.openai.api-key");
        String baseUrl = getConfigValue("ai.openai.base-url", "https://api.openai.com");
        String model = modelOverride != null ? modelOverride : getConfigValue("ai.openai.model", defaultModel("openai"));
        modelOutboundPolicy.assertAllowed(baseUrl);

        return OpenAiChatModel.builder()
                .options(OpenAiChatOptions.builder()
                        .apiKey(apiKey)
                        .baseUrl(openAiCompatibleBaseUrl(baseUrl))
                        .model(model)
                        .temperature(options.temperature()).topP(options.topP()).maxTokens(options.maxTokens())
                        .maxRetries(0).timeout(MODEL_TIMEOUT)
                        .build())
                .build();
    }

    private AnthropicChatModel createAnthropicModel(@Nullable String modelOverride, @Nullable Double temperature) {
        var options = resolveOptions("anthropic", temperature);
        String apiKey = decryptConfig("ai.anthropic.api-key");
        String model = modelOverride != null ? modelOverride : getConfigValue("ai.anthropic.model", defaultModel("anthropic"));
        String baseUrl = "https://api.anthropic.com";
        modelOutboundPolicy.assertAllowed(baseUrl);

        return AnthropicChatModel.builder()
                .options(AnthropicChatOptions.builder()
                        .apiKey(apiKey)
                        .baseUrl(baseUrl)
                        .model(Model.of(model))
                        .temperature(options.temperature()).topP(options.topP()).maxTokens(options.maxTokens())
                        .maxRetries(0).timeout(MODEL_TIMEOUT)
                        .build())
                .build();
    }

    private OllamaChatModel createOllamaModel(@Nullable String modelOverride, @Nullable Double temperature) {
        var options = resolveOptions("ollama", temperature);
        String baseUrl = getConfigValue("ai.ollama.base-url", "http://localhost:11434");
        String model = modelOverride != null ? modelOverride : getConfigValue("ai.ollama.model", defaultModel("ollama"));
        modelOutboundPolicy.assertAllowed(baseUrl);

        var api = OllamaApi.builder()
                .baseUrl(baseUrl)
                .restClientBuilder(restClientWithTimeout())
                .webClientBuilder(modelOutboundPolicy.webClientBuilder())
                .build();

        return OllamaChatModel.builder()
                .ollamaApi(api)
                .options(OllamaChatOptions.builder()
                        .model(model)
                        .temperature(options.temperature()).topP(options.topP()).numPredict(options.maxTokens())
                        .build())
                .build();
    }

    private OpenAiChatModel createGeminiModel(@Nullable String modelOverride, @Nullable Double temperature) {
        var options = resolveOptions("gemini", temperature);
        String apiKey = decryptConfig("ai.gemini.api-key");
        String baseUrl = getConfigValue("ai.gemini.base-url",
                "https://generativelanguage.googleapis.com/v1beta/openai/");
        String model = modelOverride != null ? modelOverride : getConfigValue("ai.gemini.model", defaultModel("gemini"));
        modelOutboundPolicy.assertAllowed(baseUrl);

        return OpenAiChatModel.builder()
                .options(OpenAiChatOptions.builder()
                        .apiKey(apiKey)
                        .baseUrl(openAiCompatibleBaseUrl(baseUrl))
                        .model(model)
                        .temperature(options.temperature()).topP(options.topP()).maxTokens(options.maxTokens())
                        .maxRetries(0).timeout(MODEL_TIMEOUT)
                        .build())
                .build();
    }

    private ResolvedOptions copilotConnectionOptions(ProviderConnectionService.Runtime connection,
                                                      @Nullable Double temperature) {
        var defaults = resolveOptions("github-copilot", temperature);
        Integer tokens = connection.maxTokens() != null ? connection.maxTokens() : defaults.maxTokens();
        if (tokens == null && isCopilotReasoningModel(connection.modelId())) {
            tokens = COPILOT_REASONING_DEFAULT_TOKENS;
        }
        // The runtime validates explicit values, but inherited defaults must also fit the model.
        Integer limit = connection.capabilities().maxOutputTokens();
        if (limit != null && (tokens == null || tokens > limit)) tokens = limit;
        return new ResolvedOptions(defaults.temperature(), defaults.topP(), tokens);
    }

    private ChatModel createGithubCopilotModel(@Nullable String modelOverride, ResolvedOptions options) {
        String bearerToken = copilotAuthService.getCopilotBearerToken();
        String baseUrl = copilotAuthService.getCopilotApiBaseUrl();
        String model = modelOverride != null ? modelOverride : getConfigValue("ai.github-copilot.model", defaultModel("github-copilot"));
        modelOutboundPolicy.assertAllowed(baseUrl);

        if (requiresResponsesApi(model)) {
            log.info("Using Copilot Responses API (/responses) for model: {}", model);
            return new CopilotResponsesChatModel(baseUrl, bearerToken, model, options.maxTokens());
        }

        log.debug("Using Copilot Chat Completions API (/chat/completions) for model: {}", model);
        var chatOptions = copilotOptions(model, options).mutate()
                .apiKey(bearerToken)
                .baseUrl(baseUrl)
                .customHeaders(copilotHeaders())
                .maxRetries(0).timeout(MODEL_TIMEOUT)
                .build();

        return OpenAiChatModel.builder()
                .options(chatOptions)
                .build();
    }

    public String getConfigValue(String key, String defaultValue) {
        return systemConfigRepository.findByConfigKey(key)
                .map(SystemConfig::getConfigValue)
                .filter(v -> !v.isBlank())
                .orElse(defaultValue);
    }

    public record ResolvedOptions(Double temperature, Double topP, Integer maxTokens) { }

    /** Explicit node temperature wins; other options inherit provider defaults, then SDK fallback. */
    public ResolvedOptions resolveOptions(String provider, @Nullable Double temperature) {
        if (!com.easyshell.server.service.SettingCatalog.PROVIDERS.contains(provider)) {
            throw new BusinessException(400, "Unsupported AI provider");
        }
        String prefix = "ai." + provider + ".";
        if (temperature != null) com.easyshell.server.service.SettingCatalog.validate(prefix + "temperature", temperature.toString());
        Double configuredTemperature = optionalDouble(prefix + "temperature");
        Double topP = optionalDouble(prefix + "top-p");
        String tokens = getConfigValue(prefix + "max-tokens", null);
        Integer maxTokens = null;
        if (tokens != null) {
            com.easyshell.server.service.SettingCatalog.validate(prefix + "max-tokens", tokens);
            maxTokens = Integer.valueOf(tokens);
        }
        return new ResolvedOptions(temperature != null ? temperature : configuredTemperature != null ? configuredTemperature : 0.7, topP, maxTokens);
    }

    private Double optionalDouble(String key) {
        String value = getConfigValue(key, null);
        if (value == null) return null;
        com.easyshell.server.service.SettingCatalog.validate(key, value);
        return Double.valueOf(value);
    }

    public static OpenAiChatOptions copilotOptions(String model, ResolvedOptions options) {
        var builder = OpenAiChatOptions.builder().model(model);
        if (isCopilotReasoningModel(model)) builder.maxCompletionTokens(options.maxTokens() == null
                ? COPILOT_REASONING_DEFAULT_TOKENS : options.maxTokens());
        else builder.temperature(options.temperature()).topP(options.topP()).maxTokens(options.maxTokens());
        return builder.build();
    }

    private String decryptConfig(String key) {
        String encrypted = systemConfigRepository.findByConfigKey(key)
                .map(SystemConfig::getConfigValue)
                .filter(v -> !v.isBlank())
                .orElseThrow(() -> new BusinessException(400, "未配置 " + key + "，请先在 AI 配置中设置"));
        try {
            return cryptoUtils.decrypt(encrypted);
        } catch (Exception e) {
            throw new BusinessException(400, key + " 解密失败，请重新配置");
        }
    }

    private Map<String, String> copilotHeaders() {
        var headers = new LinkedHashMap<String, String>();
        headers.put("Editor-Version", "vscode/1.80.1");
        headers.put("Editor-Plugin-Version", "copilot.vim/1.16.0");
        headers.put("Copilot-Integration-Id", "vscode-chat");
        headers.put("User-Agent", "EasyShell/1.2.0");
        return headers;
    }

    /**
     * Build model-aware OpenAiChatOptions for GitHub Copilot.
     * Reasoning models (o1, o3-mini, o4-mini, etc.) reject temperature and require
     * maxCompletionTokens instead of maxTokens.
     */
    public static OpenAiChatOptions buildCopilotChatOptions(String model) {
        return buildCopilotChatOptions(model, null);
    }

    static OpenAiChatOptions buildCopilotChatOptions(String model, @Nullable Double temperature) {
        var builder = OpenAiChatOptions.builder().model(model);
        if (isCopilotReasoningModel(model)) {
            builder.maxCompletionTokens(COPILOT_REASONING_DEFAULT_TOKENS);
        } else {
            builder.temperature(temperatureOr(temperature));
        }
        return builder.build();
    }

    private static final Set<String> COPILOT_RESPONSES_MODELS = Set.of(
            "gpt-5.4",
            "gpt-5.3-codex",
            "gpt-5.2", "gpt-5.2-codex",
            "gpt-5.1", "gpt-5.1-codex", "gpt-5.1-codex-max"
    );

    public static boolean requiresResponsesApi(String model) {
        if (model == null) return false;
        return COPILOT_RESPONSES_MODELS.contains(model.toLowerCase());
    }

    // Reference: OpenCode's copilot.go CanReason model list
    private static final Set<String> COPILOT_REASONING_MODELS = Set.of(
            "o1", "o1-mini", "o1-preview",
            "o3-mini",
            "o4-mini"
    );

    private static final java.util.List<String> COPILOT_REASONING_PREFIXES = java.util.List.of("o1-", "o3-", "o4-");

    public static com.easyshell.server.model.vo.SettingDefinitionVO.Applicability copilotSamplingApplicability() {
        var excluded = new java.util.TreeSet<>(COPILOT_RESPONSES_MODELS);
        excluded.addAll(COPILOT_REASONING_MODELS);
        return new com.easyshell.server.model.vo.SettingDefinitionVO.Applicability("ai.github-copilot.model",
                java.util.List.copyOf(excluded), COPILOT_REASONING_PREFIXES, "READ_ONLY_UNCHANGED_ECHO_ONLY");
    }

    public static boolean isCopilotReasoningModel(String model) {
        if (model == null) return false;
        String lowerModel = model.toLowerCase();
        if (COPILOT_REASONING_MODELS.contains(lowerModel)) return true;
        return COPILOT_REASONING_PREFIXES.stream().anyMatch(lowerModel::startsWith);
    }

    /**
     * Create a RestClient.Builder with the model outbound policy's pinned DNS resolver and
     * configured connect/read timeouts. LLM API calls can take 30-120s.
     */
    private RestClient.Builder restClientWithTimeout() {
        return modelOutboundPolicy.restClientBuilder();
    }

    /** Used by the AI config connection test, which builds a one-off model. */
    public void validateModelEndpoint(String baseUrl) {
        modelOutboundPolicy.assertAllowed(baseUrl);
    }

    public RestClient.Builder modelRestClientBuilder() {
        return modelOutboundPolicy.restClientBuilder();
    }

    public WebClient.Builder modelWebClientBuilder() {
        return modelOutboundPolicy.webClientBuilder();
    }

    /**
     * Spring AI 2 ChatModel implementations replace prompt options instead of merging them
     * and cast them to the provider-specific type. Build the per-call tool options from the
     * model's own defaults so the user-controlled {@code ChatModel} loop keeps its sampling
     * configuration and never hands a generic options instance to a provider model.
     */
    public static ChatOptions toolChatOptions(ChatModel model, List<ToolCallback> callbacks) {
        return toolChatOptions(model, callbacks, null);
    }

    public static ChatOptions toolChatOptions(ChatModel model, List<ToolCallback> callbacks,
                                              @Nullable String reasoningEffort) {
        return toolChatOptions(model, callbacks, reasoningEffort, false);
    }

    public static ChatOptions toolChatOptions(ChatModel model, List<ToolCallback> callbacks,
                                              @Nullable String reasoningEffort, boolean backgroundOperations) {
        ChatOptions toolOptions = ToolCallingChatOptions.builder().toolCallbacks(callbacks).build();
        ChatOptions defaults = model.getDefaultOptions();
        if (defaults == null) {
            return toolOptions;
        }
        ChatOptions.Builder builder = defaults.mutate().combineWith(toolOptions.mutate());
        return applyReasoning(builder, reasoningEffort, backgroundOperations);
    }

    static ChatOptions applyReasoning(ChatOptions.Builder builder, @Nullable String reasoningEffort,
                                      boolean backgroundOperations) {
        String normalizedEffort = normalizeReasoningEffort(reasoningEffort);
        // These SDKs otherwise impose a whole-call limit at the normal idle deadline.
        if (builder instanceof OpenAiChatOptions.Builder openAiBuilder) {
            if (backgroundOperations) openAiBuilder.timeout(OPERATIONS_MODEL_DEADLINE);
            if (normalizedEffort != null) openAiBuilder.reasoningEffort(normalizedEffort);
        } else if (builder instanceof AnthropicChatOptions.Builder anthropicBuilder) {
            if (backgroundOperations) anthropicBuilder.timeout(OPERATIONS_MODEL_DEADLINE);
            if (normalizedEffort != null) {
                anthropicBuilder.effort(com.anthropic.models.messages.OutputConfig.Effort.of(normalizedEffort));
            }
        }
        return builder.build();
    }

    public static boolean replaysOpenAiToolReasoning(ChatOptions options) {
        if (!(options instanceof OpenAiChatOptions openAi) || Boolean.FALSE.equals(openAi.getReplayReasoningContent())) {
            return false;
        }
        // Chat Completions has no standard reasoning replay field. Only send it when
        // opted in or when the endpoint is known to require it for tool use.
        if (Boolean.TRUE.equals(openAi.getReplayReasoningContent())) return true;
        if (openAi.getBaseUrl() == null) return false;
        try {
            URI endpoint = URI.create(openAi.getBaseUrl());
            return "https".equalsIgnoreCase(endpoint.getScheme())
                    && "api.deepseek.com".equalsIgnoreCase(endpoint.getHost());
        } catch (IllegalArgumentException invalidUrl) {
            return false;
        }
    }

    public static @Nullable String normalizeReasoningEffort(@Nullable String value) {
        if (value == null) return null;
        String normalized = value.trim().toLowerCase(java.util.Locale.ROOT);
        return switch (normalized) {
            case "low", "medium", "high" -> normalized;
            default -> null;
        };
    }

    /**
     * The 1.x OpenAI API appended {@code /v1/chat/completions} to the configured base URL.
     * The 2.x SDK appends only {@code /chat/completions}, so carry the version segment over
     * to keep existing OpenAI-compatible endpoint configuration working unchanged.
     */
    public static String openAiCompatibleBaseUrl(@Nullable String baseUrl) {
        String value = baseUrl == null || baseUrl.isBlank() ? "https://api.openai.com/v1" : baseUrl.trim();
        while (value.endsWith("/")) {
            value = value.substring(0, value.length() - 1);
        }
        return value.endsWith("/v1") ? value : value + "/v1";
    }
}
