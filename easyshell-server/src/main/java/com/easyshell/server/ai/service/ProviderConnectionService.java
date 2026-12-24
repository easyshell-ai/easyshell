package com.easyshell.server.ai.service;

import com.easyshell.server.ai.agent.AgentDefinitionCatalog;
import com.easyshell.server.ai.agent.AgentDefinitionSettingsService;
import com.easyshell.server.ai.service.ProviderConnectionRepository.Selection;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.entity.SystemConfig;
import com.easyshell.server.repository.SystemConfigRepository;
import com.easyshell.server.util.CryptoUtils;
import com.easyshell.server.workflow.model.ValueType;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.net.URI;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Connection registry for additional provider instances. Legacy five-provider aliases remain
 * readable by the existing factory, while new connections are addressed by stable ids.
 */
@Service
@RequiredArgsConstructor
public class ProviderConnectionService {
    public static final String DEFAULT_CHAT_KEY = "ai.model-defaults.chat";
    public static final String DEFAULT_EMBEDDING_KEY = "ai.model-defaults.embedding";
    public static final String MIGRATION_MARKER = "ai.provider-registry.migration-version";
    public static final Set<String> PROTOCOLS = Set.of(
            "OPENAI_CHAT_COMPATIBLE", "ANTHROPIC_MESSAGES", "OLLAMA", "GEMINI_COMPATIBLE", "GITHUB_COPILOT");
    public static final Set<String> AUTH_TYPES = Set.of("API_KEY", "NONE", "COPILOT_OAUTH");
    private static final Set<String> LEGACY_PROVIDERS = Set.of(
            "openai", "anthropic", "ollama", "gemini", "github-copilot");
    private static final Set<String> AGENT_SLOT_KEYS = AgentDefinitionCatalog.KEYS.stream()
            .map(key -> AgentDefinitionSettingsService.SLOT_PREFIX + key).collect(Collectors.toUnmodifiableSet());

    private final ProviderConnectionRepository repository;
    private final ProviderModelDiscoveryService discovery;
    private final SystemConfigRepository systemConfigRepository;
    private final CryptoUtils cryptoUtils;
    private final ObjectMapper json;
    private final ModelOutboundPolicy modelOutboundPolicy;

    public record ConnectionView(String id, String displayName, String preset, String protocol,
                                 String authType, String baseUrl, boolean credentialPresent,
                                 boolean enabled, boolean archived, long revision,
                                 String discoveryStatus, String discoveryError, String lastDiscoveryAt,
                                 String createdAt, String updatedAt) { }

    public record ModelView(long id, String connectionId, String modelId, String displayName,
                            String source, boolean enabled, boolean missing, String capabilitiesJson,
                            Integer contextWindow, Integer maxOutputTokens, String paramsJson,
                            String firstSeenAt, String lastSeenAt, ModelCapabilities capabilities) { }

    public record ConnectionCatalog(ConnectionView connection, List<ModelView> models) { }

    public record ChatCatalog(boolean legacyDiscovery, List<ChatGroup> groups, ModelRef systemDefault, boolean automatic) { }
    public record ChatGroup(String provider, String label, List<ChatOption> models) { }
    public record ChatOption(String model, String label, ModelCapabilities capabilities) { }

    public record ModelRef(String connectionId, String modelId) { }

    public record Runtime(String connectionId, String displayName, String protocol, String authType,
                          String baseUrl, String apiKey, long revision, String modelId,
                          Double temperature, Double topP, Integer maxTokens, ModelCapabilities capabilities) {
        public Integer contextWindow() { return capabilities.contextWindow(); }
    }

    public record CreateConnection(String displayName, String preset, String protocol, String authType,
                                   String baseUrl, String apiKey, String modelId, String modelDisplayName,
                                   Boolean enabled) { }

    public record UpdateConnection(String displayName, String baseUrl, String apiKey,
                                   boolean replaceApiKey, boolean clearCredential, Boolean enabled,
                                   long revision) { }

    public record PatchModel(Boolean enabled, String displayName, Integer contextWindow,
                             Integer maxOutputTokens, Map<String, Object> params) { }

    public record ModelDefault(String chat, String embedding, String automaticChat) { }

    public List<ConnectionView> list(boolean includeArchived) {
        return repository.listConnections(includeArchived).stream().map(this::view).toList();
    }

    public List<ModelView> models(String connectionId, boolean includeDisabled) {
        var connection = requireConnection(connectionId);
        return repository.listModels(connection.id(), includeDisabled).stream().map(this::view).toList();
    }

    public List<ConnectionCatalog> catalog() {
        var connections = repository.listConnections(false).stream().filter(ProviderConnectionRepository.ConnectionRow::enabled).toList();
        var models = enabledModels(connections);
        return connections.stream()
                .map(connection -> new ConnectionCatalog(view(connection),
                        models.getOrDefault(connection.id(), List.of()).stream().map(this::view).toList()))
                .toList();
    }

    /** Only the server can distinguish an empty managed catalog from a legacy installation. */
    public ChatCatalog chatCatalog() {
        var connections = repository.listConnections(false);
        ModelRef stored = defaultRef(DEFAULT_CHAT_KEY);
        if (connections.isEmpty()) return new ChatCatalog(legacyDiscoveryAllowed(stored), List.of(), null, false);
        var models = enabledModels(connections);
        var groups = new ArrayList<ChatGroup>();
        for (var connection : connections) {
            if (!connection.enabled()) continue;
            var options = new ArrayList<ChatOption>();
            for (var row : models.getOrDefault(connection.id(), List.of())) {
                var limits = capabilities(row, ModelCapabilities.parameters(row.paramsJson()));
                if (Boolean.FALSE.equals(limits.chat())) continue;
                String label = row.displayName();
                options.add(new ChatOption(row.modelId(), label == null || label.isBlank() ? row.modelId() : label, limits));
            }
            if (!options.isEmpty()) groups.add(new ChatGroup(connection.id(), connection.displayName(), options));
        }
        ModelRef saved = usableChatRef(stored);
        ModelRef selected = saved != null ? saved : firstUsableChatModel(connections, models);
        return new ChatCatalog(false, groups, selected, saved == null && selected != null);
    }

    private boolean legacyDiscoveryAllowed(ModelRef stored) {
        return stored == null && !migrated();
    }

    private Map<String, List<ProviderConnectionRepository.ModelRow>> enabledModels(
            List<ProviderConnectionRepository.ConnectionRow> connections) {
        var ids = connections.stream().filter(ProviderConnectionRepository.ConnectionRow::enabled)
                .map(ProviderConnectionRepository.ConnectionRow::id).toList();
        if (ids.isEmpty()) return Map.of();
        Map<String, List<ProviderConnectionRepository.ModelRow>> models = new LinkedHashMap<>();
        for (var model : repository.modelsForConnections(ids)) {
            models.computeIfAbsent(model.connectionId(), ignored -> new ArrayList<>()).add(model);
        }
        return models;
    }

    @Transactional
    public ConnectionView create(CreateConnection request, Long userId) {
        if (request == null) throw new BusinessException(400, "连接配置不能为空");
        String displayName = trim(request.displayName(), 128);
        if (displayName.isBlank()) throw new BusinessException(400, "连接名称不能为空");
        String protocol = normalizeProtocol(request.protocol());
        String authType = normalizeAuthType(request.authType(), protocol);
        String baseUrl = validateBaseUrl(request.baseUrl(), protocol);
        String encrypted = encryptOrNull(request.apiKey());
        String id = "conn_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        String preset = trim(request.preset(), 32);
        repository.insertConnection(id, displayName, preset.isBlank() ? null : preset, protocol, authType,
                baseUrl, encrypted, userId);
        if (request.modelId() != null && !request.modelId().isBlank()) {
            String modelId = trim(request.modelId(), 256);
            repository.addModel(id, modelId, trim(request.modelDisplayName(), 256).isBlank() ? modelId : trim(request.modelDisplayName(), 256),
                    "MANUAL", true, null, null, null, null);
        }
        try {
            syncModels(id, userId);
        } catch (BusinessException discoveryFailure) {
            repository.setDiscovery(id, "FAILED", discoveryFailure.getMessage());
        }
        if (Boolean.FALSE.equals(request.enabled())) {
            repository.updateConnection(id, 1, displayName, baseUrl, null, false, false);
        }
        return view(requireConnection(id));
    }

    @Transactional
    public ConnectionView update(String requestedId, UpdateConnection request) {
        var current = requireConnection(requestedId);
        String id = current.id();
        if (request == null) throw new BusinessException(400, "连接配置不能为空");
        if (request.revision() != current.revision()) throw new BusinessException(409, "连接配置已被其他会话修改，请刷新后重试");
        String displayName = request.displayName() == null ? current.displayName() : trim(request.displayName(), 128);
        if (displayName.isBlank()) throw new BusinessException(400, "连接名称不能为空");
        String baseUrl = request.baseUrl() == null ? current.baseUrl() : validateBaseUrl(request.baseUrl(), current.protocol());
        String encrypted = request.replaceApiKey() ? encryptOrNull(request.apiKey()) : null;
        if (request.clearCredential()) encrypted = null;
        int updated = repository.updateConnection(id, request.revision(), displayName, baseUrl, encrypted,
                request.enabled(), request.clearCredential());
        if (updated == 0) throw new BusinessException(409, "连接配置已被其他会话修改，请刷新后重试");
        if (!Objects.equals(baseUrl, current.baseUrl()) || encrypted != null || request.clearCredential()) {
            repository.invalidateDiscovery(id);
        }
        return view(requireConnection(id));
    }

    @Transactional
    public void archive(String requestedId, long revision) {
        String id = requireConnection(requestedId).id();
        ModelRef effectiveChat = effectiveChatDefault(false);
        if (effectiveChat != null && id.equals(effectiveChat.connectionId())) {
            throw new BusinessException(409, "该连接是默认聊天模型，请先切换默认模型");
        }
        var embedding = defaultEmbeddingRef();
        if (embedding != null && id.equals(embedding.connectionId())) {
            throw new BusinessException(409, "该连接是默认 Embedding，请先切换默认 Embedding");
        }
        requireNoPlanReference(id, null);
        requireNoAgentReference(id, null);
        requireNoWorkflowReference(id, null);
        if (repository.archiveConnection(id, revision) == 0) {
            throw new BusinessException(409, "连接配置已被其他会话修改，请刷新后重试");
        }
    }

    @Transactional
    public List<ModelView> syncModels(String requestedId, Long userId) {
        var connection = requireConnection(requestedId);
        String id = connection.id();
        if (!connection.enabled()) throw new BusinessException(409, "连接已禁用，不能同步模型");
        String apiKey = decryptOrEmpty(connection.credentialCiphertext());
        List<ProviderModelDiscoveryService.DiscoveredModel> discovered;
        try {
            discovered = discovery.discover(new ProviderModelDiscoveryService.ConnectionSpec(
                    connection.protocol(), connection.baseUrl(), apiKey));
        } catch (BusinessException failure) {
            throw failure;
        } catch (RuntimeException failure) {
            throw new BusinessException(502, "同步模型失败");
        }
        if (!repository.lockDiscoveryTarget(id, connection.revision())) {
            throw BusinessException.coded(409, "MODEL_CONNECTION_CHANGED");
        }
        List<String> seen = new ArrayList<>();
        for (var model : discovered) {
            seen.add(model.id());
            repository.upsertDiscoveredModel(id, model.id(), model.name(),
                    writeJson(model.capabilities(), "Invalid model capabilities"));
        }
        repository.markMissingExcept(id, seen);
        repository.setDiscovery(id, "SUCCESS", null);
        return repository.listModels(id, false).stream().map(this::view).toList();
    }

    public List<Map<String, Object>> preview(String protocol, String baseUrl, String apiKey) {
        String normalized = normalizeProtocol(protocol);
        String url = validateBaseUrl(baseUrl, normalized);
        return discovery.discover(new ProviderModelDiscoveryService.ConnectionSpec(normalized, url, apiKey))
                .stream().map(ProviderModelDiscoveryService.DiscoveredModel::preview).toList();
    }

    private ProviderConnectionRepository.ModelRow requireOwnedModel(String connectionId, long modelRecordId) {
        var owner = requireConnection(connectionId);
        var model = repository.findModelById(modelRecordId)
                .orElseThrow(() -> new BusinessException(404, "模型不存在"));
        if (!owner.id().equals(model.connectionId())) throw new BusinessException(404, "模型不属于该连接");
        return model;
    }

    @Transactional
    public ModelView patchModel(String connectionId, long modelRecordId, PatchModel patch) {
        requireOwnedModel(connectionId, modelRecordId);
        if (patch.params() != null) {
            toolLimit(patch.params());
            ModelCapabilities.chatSupport(patch.params());
        }
        String params = patch.params() == null ? null : writeJson(patch.params(), "模型参数无效");
        if (repository.updateModel(modelRecordId, patch.enabled(), trim(patch.displayName(), 256),
                patch.contextWindow(), patch.maxOutputTokens(), params) == 0) {
            throw new BusinessException(404, "模型不存在");
        }
        return view(repository.findModelById(modelRecordId).orElseThrow(() -> new BusinessException(404, "模型不存在")));
    }

    @Transactional
    public void deleteModel(String requestedId, long modelRecordId) {
        var model = requireOwnedModel(requestedId, modelRecordId);
        var target = new ModelRef(model.connectionId(), model.modelId());
        if (target.equals(resolvedDefault(DEFAULT_CHAT_KEY))) {
            throw new BusinessException(409, "该模型是默认聊天模型，请先切换");
        }
        if (target.equals(defaultEmbeddingRef())) {
            throw new BusinessException(409, "该模型是默认 Embedding，请先切换");
        }
        requireNoPlanReference(target.connectionId(), target.modelId());
        requireNoAgentReference(target.connectionId(), target.modelId());
        requireNoWorkflowReference(target.connectionId(), target.modelId());
        repository.deleteModel(modelRecordId);
    }

    /**
     * Explicit, idempotent import of the legacy five-provider slots into stable connections.
     * It copies the existing encrypted credential verbatim and does not contact any provider.
     */
    @Transactional
    public List<ConnectionView> importLegacy(Long userId) {
        List<String> imported = new ArrayList<>();
        for (String provider : List.of("openai", "anthropic", "gemini", "ollama", "github-copilot")) {
            String id = "conn_legacy_" + provider;
            var existing = repository.findConnection(id);
            if (existing.isPresent()) {
                if (existing.get().archivedAt() == null) imported.add(id);
                continue;
            }
            String apiKeyEncrypted = configRaw("ai." + provider + ".api-key");
            String baseUrl = configRaw("ai." + provider + ".base-url");
            String model = configRaw("ai." + provider + ".model");
            boolean configured = switch (provider) {
                // Default seed values are not evidence that an operator configured a provider.
                case "ollama" -> baseUrl != null && !baseUrl.isBlank()
                        && (!"http://localhost:11434".equals(baseUrl.replaceAll("/+$", ""))
                            || (model != null && !model.isBlank() && !"llama3".equals(model)));
                case "github-copilot" -> configRaw("ai.github-copilot.oauth-token") != null;
                default -> apiKeyEncrypted != null;
            };
            if (!configured) continue;
            String protocol = switch (provider) {
                case "anthropic" -> "ANTHROPIC_MESSAGES";
                case "ollama" -> "OLLAMA";
                case "gemini" -> "GEMINI_COMPATIBLE";
                case "github-copilot" -> "GITHUB_COPILOT";
                default -> "OPENAI_CHAT_COMPATIBLE";
            };
            String auth = "ollama".equals(provider) ? "NONE"
                    : "github-copilot".equals(provider) ? "COPILOT_OAUTH" : "API_KEY";
            String effectiveBase = baseUrl == null || baseUrl.isBlank() ? switch (protocol) {
                case "OPENAI_CHAT_COMPATIBLE" -> "https://api.openai.com";
                case "GEMINI_COMPATIBLE" -> "https://generativelanguage.googleapis.com/v1beta/openai";
                case "ANTHROPIC_MESSAGES" -> "https://api.anthropic.com";
                case "OLLAMA" -> "http://localhost:11434";
                default -> null;
            } : baseUrl;
            repository.insertConnection(id, legacyLabel(provider), provider, protocol, auth,
                    effectiveBase, apiKeyEncrypted, userId);
            String effectiveModel = model == null || model.isBlank() ? legacyDefaultModel(provider) : model;
            if (!repository.findModel(id, effectiveModel).isPresent()) {
                Map<String, Object> params = new LinkedHashMap<>();
                putParam(params, "temperature", configRaw("ai." + provider + ".temperature"));
                putParam(params, "topP", configRaw("ai." + provider + ".top-p"));
                putParam(params, "maxTokens", configRaw("ai." + provider + ".max-tokens"));
                putParam(params, "contextWindow", configRaw("ai." + provider + ".context-window"));
                repository.addModel(id, effectiveModel, effectiveModel, "MANUAL", true,
                        null, integerValue(params.get("contextWindow")), integerValue(params.get("maxTokens")),
                        params.isEmpty() ? null : writeJson(params, "旧模型参数无效"));
            }
            imported.add(id);
        }
        if (defaultRef(DEFAULT_CHAT_KEY) == null) {
            String provider = configRaw("ai.default.provider");
            if (provider != null && imported.contains("conn_legacy_" + provider)) {
                String model = configRaw("ai." + provider + ".model");
                saveConfig(DEFAULT_CHAT_KEY, "conn_legacy_" + provider + "|"
                        + (model == null || model.isBlank() ? legacyDefaultModel(provider) : model));
            }
        }
        if (defaultRef(DEFAULT_EMBEDDING_KEY) == null) {
            String provider = configRaw("ai.memory.embedding-provider");
            String model = configRaw("ai.memory.embedding-model");
            String connectionId = switch (provider == null ? "" : provider) {
                case "openai" -> "conn_legacy_openai";
                case "gemini" -> "conn_legacy_gemini";
                case "ollama" -> "conn_legacy_ollama";
                case "dashscope", "aliyun", "qwen" -> importDashScope(userId);
                default -> null;
            };
            if (connectionId != null && (imported.contains(connectionId) || "conn_legacy_dashscope".equals(connectionId))) {
                String embeddingModel = model == null || model.isBlank()
                        ? (connectionId.contains("dashscope") ? "text-embedding-v3" : "text-embedding-3-small") : model;
                if (repository.findModel(connectionId, embeddingModel).isEmpty()) {
                    repository.addModel(connectionId, embeddingModel, embeddingModel, "MANUAL", true,
                            null, null, null, "{\"chat\":false}");
                }
                saveConfig(DEFAULT_EMBEDDING_KEY, connectionId + "|" + embeddingModel);
            }
        }
        return imported.stream().map(id -> view(requireConnection(id))).toList();
    }

    private String importDashScope(Long userId) {
        String id = "conn_legacy_dashscope";
        if (repository.findConnection(id).isEmpty()) {
            String ciphertext = configRaw("ai.openai.api-key");
            String baseUrl = configRaw("ai.openai.base-url");
            repository.insertConnection(id, "DashScope (legacy import)", "dashscope",
                    "OPENAI_CHAT_COMPATIBLE", "API_KEY",
                    baseUrl == null || baseUrl.isBlank() ? "https://dashscope.aliyuncs.com/compatible-mode" : baseUrl,
                    ciphertext, userId);
        }
        return id;
    }

    private String legacyLabel(String provider) {
        return switch (provider) {
            case "openai" -> "OpenAI (legacy import)";
            case "anthropic" -> "Anthropic (legacy import)";
            case "gemini" -> "Gemini (legacy import)";
            case "ollama" -> "Ollama (legacy import)";
            default -> "GitHub Copilot (legacy import)";
        };
    }

    private String legacyDefaultModel(String provider) {
        return switch (provider) {
            case "openai" -> "gpt-4o";
            case "anthropic" -> "claude-sonnet-4-20250514";
            case "ollama" -> "llama3";
            case "gemini" -> "gemini-2.0-flash";
            default -> "gpt-4o";
        };
    }

    private String configRaw(String key) {
        return systemConfigRepository.findByConfigKey(key).map(SystemConfig::getConfigValue)
                .filter(value -> !value.isBlank()).orElse(null);
    }

    private void putParam(Map<String, Object> params, String key, String raw) {
        if (raw == null || raw.isBlank()) return;
        try {
            params.put(key, json.readValue(raw, Object.class));
        } catch (Exception ignored) {
            // Invalid legacy values are left out instead of failing the whole import.
        }
    }

    private Integer integerValue(Object value) {
        return value instanceof Number number ? number.intValue() : null;
    }

    /** Idempotent startup migration for deployments that still use the legacy five slots. */
    @Transactional
    public List<ConnectionView> migrateLegacyOnce(Long userId) {
        if (systemConfigRepository.findByConfigKey(MIGRATION_MARKER).isPresent()) return List.of();
        List<ConnectionView> imported = importLegacy(userId);
        saveConfig(MIGRATION_MARKER, "1");
        return imported;
    }

    public boolean migrated() {
        return systemConfigRepository.findByConfigKey(MIGRATION_MARKER).isPresent();
    }

    @Transactional
    public ModelDefault modelDefaults() {
        ModelRef saved = effectiveChatDefault(true);
        ModelRef automatic = saved == null ? firstUsableChatModel(repository.listConnections(false)) : null;
        return new ModelDefault(refString(saved), refString(defaultEmbeddingRef()), refString(automatic));
    }

    @Transactional
    public ModelDefault setModelDefaults(String chat, String embedding) {
        if (chat != null) {
            ModelRef ref = parseRef(chat);
            ModelRef resolved = usableChatRef(ref);
            if (ref != null && resolved == null) throw BusinessException.coded(400, "CHAT_MODEL_UNAVAILABLE");
            saveConfig(DEFAULT_CHAT_KEY, refString(resolved));
        }
        if (embedding != null) {
            ModelRef ref = parseRef(embedding);
            saveConfig(DEFAULT_EMBEDDING_KEY, ref == null ? "" : refString(requireUsableModel(ref)));
        }
        return modelDefaults();
    }

    private ModelRef firstUsableChatModel(List<ProviderConnectionRepository.ConnectionRow> connections) {
        return firstUsableChatModel(connections, enabledModels(connections));
    }

    private ModelRef firstUsableChatModel(List<ProviderConnectionRepository.ConnectionRow> connections,
                                         Map<String, List<ProviderConnectionRepository.ModelRow>> models) {
        for (var connection : connections) {
            for (var model : models.getOrDefault(connection.id(), List.of())) {
                if (usableForChat(model)) {
                    return new ModelRef(connection.id(), model.modelId());
                }
            }
        }
        return null;
    }

    private ModelRef effectiveChatDefault(boolean persist) {
        ModelRef stored = defaultRef(DEFAULT_CHAT_KEY);
        if (stored == null) return null;
        ModelRef resolved = usableChatRef(stored);
        if (resolved != null) return resolved;
        ModelRef fallback = firstUsableChatModel(repository.listConnections(false));
        if (fallback != null) {
            if (persist) saveConfig(DEFAULT_CHAT_KEY, refString(fallback));
            return fallback;
        }
        return resolveStoredRef(stored);
    }

    private ModelRef usableChatRef(ModelRef ref) {
        if (ref == null) return null;
        var connection = repository.findConnection(ref.connectionId()).orElse(null);
        if (connection == null || !connection.enabled() || connection.archivedAt() != null) return null;
        var model = repository.findModel(connection.id(), ref.modelId()).orElse(null);
        return usableForChat(model) ? new ModelRef(connection.id(), model.modelId()) : null;
    }

    private static boolean usableForChat(ProviderConnectionRepository.ModelRow model) {
        return model != null && model.enabled() && !model.missing()
                && ModelCapabilities.permitsChat(model.paramsJson(), model.capabilitiesJson());
    }

    /** Returns null for a legacy provider alias, so existing factories keep working unchanged. */
    public Runtime resolveRuntime(String provider, String modelOverride) {
        String key = provider == null || provider.isBlank() || "default".equals(provider) ? null : provider.trim();
        if (key == null) {
            ModelRef stored = defaultRef(DEFAULT_CHAT_KEY);
            ModelRef defaultRef = usableChatRef(stored);
            if (defaultRef == null) {
                var connections = repository.listConnections(false);
                if (connections.isEmpty() && legacyDiscoveryAllowed(stored)) return null;
                defaultRef = firstUsableChatModel(connections);
                if (defaultRef == null) throw BusinessException.coded(409, "CHAT_MODEL_UNAVAILABLE");
            }
            return runtime(defaultRef.connectionId(), modelOverride != null && !modelOverride.isBlank()
                    ? modelOverride : defaultRef.modelId());
        }
        if (!key.startsWith("conn_")) {
            if (LEGACY_PROVIDERS.contains(key)) return null;
            throw new BusinessException(400, "不支持的模型连接: " + key);
        }
        return runtime(key, modelOverride);
    }

    public Runtime resolveEmbeddingRuntime(String provider, String modelOverride) {
        ModelRef defaultRef = defaultRef(DEFAULT_EMBEDDING_KEY);
        String key = provider == null || provider.isBlank() || "default".equals(provider) ? null : provider.trim();
        if (key == null) {
            if (defaultRef == null) return null;
            if (modelOverride == null || modelOverride.isBlank()) {
                return embeddingRuntime(defaultRef.connectionId(), defaultRef.modelId());
            }
            return embeddingRuntime(requireUsableModel(defaultRef).connectionId(), modelOverride);
        }
        if (!key.startsWith("conn_")) {
            // A configured connection default takes precedence over the legacy embedding keys.
            if (defaultRef != null && LEGACY_PROVIDERS.contains(key)) {
                return embeddingRuntime(defaultRef.connectionId(), defaultRef.modelId());
            }
            return null;
        }
        return embeddingRuntime(key, modelOverride);
    }

    public ModelRef defaultChatRef() { return effectiveChatDefault(false); }
    public ModelRef defaultEmbeddingRef() { return resolvedDefault(DEFAULT_EMBEDDING_KEY); }

    public boolean isConnectionId(String provider) {
        return provider != null && provider.startsWith("conn_");
    }

    public void requireProviderReference(String provider, String model) {
        if (provider == null || provider.isBlank() || LEGACY_PROVIDERS.contains(provider)) return;
        if (!isConnectionId(provider)) throw new BusinessException(400, "不支持的模型供应商: " + provider);
        var connection = requireConnection(provider);
        if (!connection.enabled()) throw new BusinessException(409, "模型连接已禁用");
        if (!provider.equals(connection.id())) throw BusinessException.coded(400, "NONCANONICAL_AGENT_MODEL");
        if (model == null || model.isBlank()) return;
        var selected = repository.findModel(provider, model)
                .orElseThrow(() -> new BusinessException(400, "模型不在该连接的目录中: " + model));
        if (!model.equals(selected.modelId())) throw BusinessException.coded(400, "NONCANONICAL_AGENT_MODEL");
    }

    /** Existing overrides may have been stored under a catalog collation alias. */
    public List<AgentDefinitionCatalog.Slot> resolveAgentSlots(List<AgentDefinitionCatalog.Slot> slots) {
        var selections = slots.stream().filter(slot -> slot.modelProvider() != null
                        && !LEGACY_PROVIDERS.contains(slot.modelProvider()))
                .map(slot -> new Selection(slot.modelProvider(), slot.modelName())).distinct().toList();
        if (selections.isEmpty()) return slots;
        if (selections.size() > AGENT_SLOT_KEYS.size() || selections.stream().anyMatch(s -> !isConnectionId(s.provider()))) {
            throw invalidAgentConfig();
        }
        var resolved = new LinkedHashMap<Selection, ModelRef>();
        for (var binding : repository.bindings(selections)) {
            if (!binding.active() || binding.modelId() == null) throw invalidAgentConfig();
            resolved.put(binding.requested(), new ModelRef(binding.connectionId(), binding.modelId()));
        }
        if (resolved.size() != selections.size()) throw invalidAgentConfig();
        return slots.stream().map(slot -> {
            var ref = resolved.get(new Selection(slot.modelProvider(), slot.modelName()));
            if (ref == null) return slot;
            return new AgentDefinitionCatalog.Slot(slot.key(), slot.displayName(), slot.systemPrompt(),
                    ref.connectionId(), ref.modelId(), slot.canBePrimary(), slot.canBeSubagent(), slot.shippedRole());
        }).toList();
    }

    private Runtime runtime(String requestedId, String modelOverride) {
        var connection = requireConnection(requestedId);
        String connectionId = connection.id();
        if (!connection.enabled()) throw new BusinessException(409, "模型连接已禁用");
        String modelId = modelOverride == null ? "" : modelOverride.trim();
        if (modelId.isBlank()) {
            ModelRef defaultRef = defaultChatRef();
            if (defaultRef != null && connectionId.equals(defaultRef.connectionId())) modelId = defaultRef.modelId();
            else modelId = repository.listModels(connectionId, false).stream()
                    .filter(ProviderConnectionService::usableForChat)
                    .findFirst().map(ProviderConnectionRepository.ModelRow::modelId).orElse("");
        }
        if (modelId.isBlank()) throw new BusinessException(409, "该连接没有可用模型，请先同步并启用模型");
        var model = requireEnabledModel(connectionId, modelId);
        Map<String, Object> params = ModelCapabilities.parameters(model.paramsJson());
        var limits = capabilities(model, params);
        if (Boolean.FALSE.equals(limits.chat())) throw BusinessException.coded(400, "CHAT_MODEL_UNAVAILABLE");
        var maxTokens = integer(params.get("maxTokens"));
        if (maxTokens != null && limits.maxOutputTokens() != null && maxTokens > limits.maxOutputTokens()) {
            throw BusinessException.coded(400, "MODEL_OUTPUT_LIMIT_EXCEEDED");
        }
        return new Runtime(connectionId, connection.displayName(), connection.protocol(), connection.authType(),
                connection.baseUrl(), decryptOrEmpty(connection.credentialCiphertext()), connection.revision(),
                model.modelId(), number(params.get("temperature")), number(params.get("topP")), maxTokens, limits);
    }

    private ModelCapabilities capabilities(ProviderConnectionRepository.ModelRow model, Map<String, Object> params) {
        var discovered = ModelCapabilities.discovered(model.capabilitiesJson());
        return discovered.restrictedBy(toolLimit(params), model.contextWindow(), model.maxOutputTokens(),
                ModelCapabilities.chatSupport(params));
    }

    // A server-configured model limit of zero means no function calling. Absence means unknown.
    static Integer toolLimit(Map<String, Object> params) {
        Object value = params.get("maxTools");
        if (value == null) return null;
        if (value instanceof Integer limit && limit >= 0) return limit;
        throw BusinessException.coded(400, "INVALID_MODEL_MAX_TOOLS");
    }

    private Runtime embeddingRuntime(String requestedId, String modelOverride) {
        var connection = requireConnection(requestedId);
        String connectionId = connection.id();
        if (!connection.enabled()) throw new BusinessException(409, "Embedding 连接已禁用");
        String modelId = modelOverride == null ? "" : modelOverride.trim();
        if (modelId.isBlank()) {
            ModelRef defaultRef = defaultEmbeddingRef();
            if (defaultRef != null && connectionId.equals(defaultRef.connectionId())) modelId = defaultRef.modelId();
            else modelId = repository.listModels(connectionId, false).stream()
                    .filter(candidate -> candidate.enabled() && !candidate.missing())
                    .findFirst().map(ProviderConnectionRepository.ModelRow::modelId).orElse("");
        }
        if (modelId.isBlank()) throw new BusinessException(409, "该连接没有可用 Embedding 模型");
        var model = requireEnabledModel(connectionId, modelId);
        return new Runtime(connectionId, connection.displayName(), connection.protocol(), connection.authType(),
                connection.baseUrl(), decryptOrEmpty(connection.credentialCiphertext()), connection.revision(),
                model.modelId(), null, null, null, ModelCapabilities.UNKNOWN);
    }

    private void requireNoPlanReference(String connectionId, String modelId) {
        boolean referenced = repository.hasPlanReference(connectionId, modelId,
                definitions -> references(definitions, false, connectionId, modelId));
        if (referenced) {
            String subject = modelId == null ? "该连接" : "该模型";
            throw new BusinessException(409, "MODEL_IN_USE_BY_PLAN", subject + "仍被定时任务或运维计划引用，请先修改对应模型配置");
        }
    }

    private void requireNoWorkflowReference(String connectionId, String modelId) {
        if (repository.hasWorkflowReference(definitions -> references(definitions, true, connectionId, modelId))) {
            throw BusinessException.coded(409, "MODEL_IN_USE_BY_WORKFLOW");
        }
    }

    private boolean references(List<String> definitions, boolean workflow, String connectionId, String modelId) {
        var reader = json.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
        var selections = new ArrayList<Selection>();
        for (String definition : definitions) {
            if (definition == null || definition.isBlank()) continue;
            try {
                JsonNode root = reader.readTree(definition);
                if (root == null || !root.isObject()) continue;
                if (workflow) {
                    for (var node : root.path("nodes")) {
                        var config = node.path("config");
                        if (!config.hasNonNull("provider")) continue;
                        addSelection(workflowConfigString(config.get("provider")),
                                workflowConfigString(config.get("model")), selections);
                    }
                } else {
                    addSelection(root.path("provider").textValue(), root.path("model").textValue(), selections);
                }
            } catch (JsonProcessingException malformed) {
                // A malformed definition must not hide references in later rows.
            }
        }
        return references(selections, connectionId, modelId);
    }

    private String workflowConfigString(JsonNode value) throws JsonProcessingException {
        if (value == null || value.isNull()) return null;
        if (value.isTextual()) return value.textValue();
        return ValueType.renderToString(json.treeToValue(value, Object.class), null);
    }

    private static void addSelection(String provider, String model, List<Selection> selections) {
        if (provider == null || provider.isBlank()) return;
        selections.add(new Selection(provider.trim(), model == null ? null : model.trim()));
    }

    private boolean references(List<Selection> selections, String connectionId, String modelId) {
        var candidates = selections.stream().filter(s -> modelId == null || s.model() != null).distinct().toList();
        for (var selection : candidates) {
            if (connectionId.equals(selection.provider()) && (modelId == null || modelId.equals(selection.model()))) return true;
        }
        // Disabled connections and stale model selections still protect the owning connection.
        for (int i = 0; i < candidates.size(); i += 64) {
            var batch = candidates.subList(i, Math.min(i + 64, candidates.size()));
            for (var binding : repository.bindings(batch)) {
                if (connectionId.equals(binding.connectionId()) && (modelId == null || modelId.equals(binding.modelId()))) return true;
            }
        }
        return false;
    }

    private void requireNoAgentReference(String connectionId, String modelId) {
        var slots = systemConfigRepository.valuesFor(AGENT_SLOT_KEYS);
        var selections = new ArrayList<Selection>();
        var reader = json.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY);
        for (String key : AGENT_SLOT_KEYS) {
            if (!slots.containsKey(key)) continue;
            String value = slots.get(key);
            if (value == null || value.isBlank()) throw invalidAgentConfig();
            JsonNode slot;
            try {
                slot = reader.readTree(value);
            } catch (JsonProcessingException malformed) {
                throw invalidAgentConfig();
            }
            if (slot == null || !slot.isObject()) throw invalidAgentConfig();
            String name = slot.path("displayName").textValue();
            String prompt = slot.path("systemPrompt").textValue();
            if (name == null || name.isBlank() || name.length() > 100
                    || prompt == null || prompt.isBlank() || prompt.length() > 100000) throw invalidAgentConfig();
            String provider = agentOverride(slot.get("modelProvider"), 64);
            String model = agentOverride(slot.get("modelName"), 256);
            if (provider == null && model == null) continue;
            if (provider == null || model == null) throw invalidAgentConfig();
            if (LEGACY_PROVIDERS.contains(provider)) continue;
            if (!isConnectionId(provider)) throw invalidAgentConfig();
            selections.add(new Selection(provider, model));
        }
        if (references(selections, connectionId, modelId)) {
            throw BusinessException.coded(409, "MODEL_IN_USE_BY_AGENT");
        }
    }

    private static String agentOverride(JsonNode field, int limit) {
        if (field == null || field.isNull()) return null;
        if (!field.isTextual()) throw invalidAgentConfig();
        if (field.textValue().isBlank()) return null;
        String value = field.textValue().trim();
        if (value.isBlank() || value.length() > limit) throw invalidAgentConfig();
        return value;
    }

    private static BusinessException invalidAgentConfig() {
        return BusinessException.coded(409, "INVALID_WORKSPACE_AGENT_CONFIG");
    }

    private ModelRef requireUsableModel(ModelRef ref) {
        var connection = requireConnection(ref.connectionId());
        if (!connection.enabled()) throw new BusinessException(409, "模型连接已禁用");
        var model = requireEnabledModel(connection.id(), ref.modelId());
        return new ModelRef(connection.id(), model.modelId());
    }

    private ProviderConnectionRepository.ModelRow requireEnabledModel(String connectionId, String modelId) {
        var model = repository.findModel(connectionId, modelId)
                .orElseThrow(() -> new BusinessException(400, "模型不在该连接的目录中"));
        if (!model.enabled()) throw new BusinessException(409, "模型已停用");
        if (model.missing()) throw new BusinessException(409, "模型已不在供应商目录中");
        return model;
    }

    private ProviderConnectionRepository.ConnectionRow requireConnection(String id) {
        if (id == null || id.isBlank()) throw new BusinessException(404, "模型连接不存在");
        var connection = repository.findConnection(id).orElseThrow(() -> new BusinessException(404, "模型连接不存在"));
        if (connection.archivedAt() != null) throw new BusinessException(409, "模型连接已归档");
        return connection;
    }

    private ConnectionView view(ProviderConnectionRepository.ConnectionRow row) {
        return new ConnectionView(row.id(), row.displayName(), row.preset(), row.protocol(), row.authType(),
                row.baseUrl(), row.credentialCiphertext() != null && !row.credentialCiphertext().isBlank(),
                row.enabled(), row.archivedAt() != null, row.revision(), row.discoveryStatus(), row.discoveryError(),
                text(row.lastDiscoveryAt()), text(row.createdAt()), text(row.updatedAt()));
    }

    private ModelView view(ProviderConnectionRepository.ModelRow row) {
        var limits = capabilities(row, ModelCapabilities.parameters(row.paramsJson()));
        return new ModelView(row.id(), row.connectionId(), row.modelId(), row.displayName(), row.source(),
                row.enabled(), row.missing(), row.capabilitiesJson(), limits.contextWindow(), limits.maxOutputTokens(),
                row.paramsJson(), text(row.firstSeenAt()), text(row.lastSeenAt()), limits);
    }

    private ModelRef defaultRef(String key) {
        String value = systemConfigRepository.findByConfigKey(key).map(SystemConfig::getConfigValue).orElse("");
        // Earlier migrations saved the seed even when there was no OpenAI connection.
        if (DEFAULT_EMBEDDING_KEY.equals(key) && "conn_legacy_openai|text-embedding-3-small".equals(value)
                && repository.findConnection("conn_legacy_openai").isEmpty()) return null;
        return parseRef(value);
    }

    private ModelRef resolvedDefault(String key) {
        ModelRef stored = defaultRef(key);
        return stored == null ? null : resolveStoredRef(stored);
    }

    // A disabled or missing model can still be referenced; a stale model still has an owner.
    private ModelRef resolveStoredRef(ModelRef stored) {
        return repository.findModel(stored.connectionId(), stored.modelId())
                .map(row -> new ModelRef(row.connectionId(), row.modelId()))
                .orElseGet(() -> repository.findConnection(stored.connectionId())
                        .map(owner -> new ModelRef(owner.id(), stored.modelId())).orElse(stored));
    }

    private static String refString(ModelRef ref) {
        return ref == null ? "" : ref.connectionId() + "|" + ref.modelId();
    }

    private ModelRef parseRef(String value) {
        if (value == null || value.isBlank()) return null;
        int index = value.indexOf('|');
        if (index <= 0 || index == value.length() - 1) throw new BusinessException(409, "模型默认引用无效");
        return new ModelRef(value.substring(0, index), value.substring(index + 1));
    }

    private void saveConfig(String key, String value) {
        SystemConfig config = systemConfigRepository.findByConfigKey(key).orElseGet(() -> {
            SystemConfig fresh = new SystemConfig();
            fresh.setConfigKey(key);
            fresh.setConfigGroup("ai-models");
            fresh.setDescription(key);
            return fresh;
        });
        config.setConfigValue(value);
        systemConfigRepository.save(config);
    }

    private String normalizeProtocol(String protocol) {
        String value = protocol == null ? "" : protocol.trim().toUpperCase();
        if (!PROTOCOLS.contains(value)) throw new BusinessException(400, "不支持的连接协议");
        return value;
    }

    private String normalizeAuthType(String authType, String protocol) {
        if ("GITHUB_COPILOT".equals(protocol)) return "COPILOT_OAUTH";
        if ("OLLAMA".equals(protocol)) return "NONE";
        String value = authType == null || authType.isBlank() ? "API_KEY" : authType.trim().toUpperCase();
        if (!AUTH_TYPES.contains(value) || "COPILOT_OAUTH".equals(value) && !"GITHUB_COPILOT".equals(protocol)) {
            throw new BusinessException(400, "不支持的认证方式");
        }
        return value;
    }

    private String validateBaseUrl(String baseUrl, String protocol) {
        String value;
        if (baseUrl == null || baseUrl.isBlank()) {
            value = "OLLAMA".equals(protocol) ? "http://localhost:11434"
                    : "GEMINI_COMPATIBLE".equals(protocol) ? "https://generativelanguage.googleapis.com/v1beta/openai"
                    : "ANTHROPIC_MESSAGES".equals(protocol) ? "https://api.anthropic.com" : null;
        } else {
            value = baseUrl.trim();
        }
        if (value == null) {
            return null;
        }
        URI uri;
        try {
            uri = URI.create(value);
        } catch (IllegalArgumentException invalid) {
            throw new BusinessException(400, "连接地址必须是 HTTP(S) URL");
        }
        if (!Set.of("http", "https").contains(uri.getScheme()) || uri.getHost() == null || uri.getUserInfo() != null) {
            throw new BusinessException(400, "连接地址必须是 HTTP(S) URL 且不能包含用户信息");
        }
        // Saved connection targets obey the same model-only policy; the web-fetch policy is
        // untouched and the allowlist defaults to empty.
        modelOutboundPolicy.assertAllowed(uri);
        return value;
    }

    private String encryptOrNull(String value) {
        if (value == null || value.isBlank()) return null;
        return cryptoUtils.encrypt(value);
    }

    private String decryptOrEmpty(String ciphertext) {
        if (ciphertext == null || ciphertext.isBlank()) return "";
        try {
            return cryptoUtils.decrypt(ciphertext);
        } catch (Exception invalid) {
            throw new BusinessException(409, "连接凭据无法解密，请重新保存");
        }
    }

    private String writeJson(Object value, String message) {
        try {
            return json.writeValueAsString(value);
        } catch (Exception invalid) {
            throw new BusinessException(400, message);
        }
    }

    private Double number(Object value) {
        return value instanceof Number number ? number.doubleValue() : null;
    }

    private Integer integer(Object value) {
        return value instanceof Number number ? number.intValue() : null;
    }

    private String text(Instant instant) { return instant == null ? null : instant.toString(); }

    private String trim(String value, int max) {
        if (value == null) return "";
        String trimmed = value.trim();
        return trimmed.length() <= max ? trimmed : trimmed.substring(0, max);
    }
}
