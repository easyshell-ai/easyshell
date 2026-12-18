package com.easyshell.server.config;

import com.easyshell.server.ai.agent.AgentDefinition;
import com.easyshell.server.ai.agent.AgentDefinitionRepository;
import com.easyshell.server.ai.resource.ResourceAgentService;
import com.easyshell.server.model.entity.SystemConfig;
import com.easyshell.server.repository.SystemConfigRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;


@Slf4j
@Component
@RequiredArgsConstructor
public class DataInitializer {

    private final SystemConfigRepository systemConfigRepository;
    private final AgentDefinitionRepository agentDefinitionRepository;
    private final com.easyshell.server.repository.SetupStateRepository setupState;

    /** Serialize default-data writes without creating accounts or requiring ACL backfill. */
    @Transactional
    public void initialize() {
        setupState.lock();
        initSystemConfigs();
        initAiConfigs();
        initAiChannelConfigs();
        initAiRiskConfigs();
        initAgenticDefaults();
        initAgentDefinitions();
        initMemoryAndSopConfigs();
    }

    private void initSystemConfigs() {
        createConfigIfAbsent("server.external-url", "", "config.desc.server_external_url", "system");
        createConfigIfAbsent("agent.heartbeat.interval", "30", "config.desc.agent_heartbeat_interval", "agent");
        createConfigIfAbsent("agent.metrics.interval", "60", "config.desc.agent_metrics_interval", "agent");
        createConfigIfAbsent("task.default.timeout", "600", "config.desc.task_default_timeout", "task");
        createConfigIfAbsent("system.session.timeout", "3600", "config.desc.system_session_timeout", "system");
        log.info("System configs initialized");
    }

    private void createConfigIfAbsent(String key, String value, String description, String group) {
        var existing = systemConfigRepository.findByConfigKey(key);
        if (existing.isEmpty()) {
            SystemConfig config = new SystemConfig();
            config.setConfigKey(key);
            config.setConfigValue(value);
            config.setDescription(description);
            config.setConfigGroup(group);
            systemConfigRepository.save(config);
            log.info("Created system config: {} = {}", key, value);
        }
    }

    private void initAiConfigs() {
        createConfigIfAbsent("ai.enabled", "true", "config.desc.ai_enabled", "ai");
        createConfigIfAbsent("ai.default.provider", "openai", "config.desc.ai_default_provider", "ai");
        createConfigIfAbsent("ai.openai.api-key", "", "config.desc.ai_openai_api_key", "ai");
        createConfigIfAbsent("ai.openai.model", "gpt-4o", "config.desc.ai_openai_model", "ai");
        createConfigIfAbsent("ai.openai.base-url", "https://api.openai.com", "config.desc.ai_openai_base_url", "ai");
        createConfigIfAbsent("ai.anthropic.api-key", "", "config.desc.ai_anthropic_api_key", "ai");
        createConfigIfAbsent("ai.anthropic.model", "claude-sonnet-4-20250514", "config.desc.ai_anthropic_model", "ai");
        createConfigIfAbsent("ai.ollama.base-url", "http://localhost:11434", "config.desc.ai_ollama_base_url", "ai");
        createConfigIfAbsent("ai.ollama.model", "llama3", "config.desc.ai_ollama_model", "ai");
        createConfigIfAbsent("ai.gemini.api-key", "", "config.desc.ai_gemini_api_key", "ai");
        createConfigIfAbsent("ai.gemini.model", "gemini-2.0-flash", "config.desc.ai_gemini_model", "ai");
        createConfigIfAbsent("ai.gemini.base-url",
                "https://generativelanguage.googleapis.com/v1beta/openai/",
                "config.desc.ai_gemini_base_url", "ai");
        // GitHub Copilot (OpenAI-compatible protocol)
        createConfigIfAbsent("ai.github-copilot.oauth-token", "", "config.desc.ai_github_copilot_oauth_token", "ai");
        createConfigIfAbsent("ai.github-copilot.model", "gpt-4o", "config.desc.ai_github_copilot_model", "ai");
        createConfigIfAbsent("ai.github-copilot.base-url",
                "https://api.githubcopilot.com",
                "config.desc.ai_github_copilot_base_url", "ai");
        log.info("AI configs initialized");
    }

    private void initAiChannelConfigs() {
        // Telegram Bot
        createConfigIfAbsent("ai.channel.telegram.enabled", "false", "config.desc.ai_channel_telegram_enabled", "ai-channel");
        createConfigIfAbsent("ai.channel.telegram.bot-token", "", "config.desc.ai_channel_telegram_bot_token", "ai-channel");
        createConfigIfAbsent("ai.channel.telegram.allowed-chat-ids", "", "config.desc.ai_channel_telegram_allowed_chat_ids", "ai-channel");

        // Discord Bot
        createConfigIfAbsent("ai.channel.discord.enabled", "false", "config.desc.ai_channel_discord_enabled", "ai-channel");
        createConfigIfAbsent("ai.channel.discord.bot-token", "", "config.desc.ai_channel_discord_bot_token", "ai-channel");
        createConfigIfAbsent("ai.channel.discord.allowed-channel-ids", "", "config.desc.ai_channel_discord_allowed_channel_ids", "ai-channel");

        // DingTalk
        createConfigIfAbsent("ai.channel.dingtalk.enabled", "false", "config.desc.ai_channel_dingtalk_enabled", "ai-channel");
        createConfigIfAbsent("ai.channel.dingtalk.mode", "webhook", "config.desc.ai_channel_dingtalk_mode", "ai-channel");
        createConfigIfAbsent("ai.channel.dingtalk.webhook-url", "", "config.desc.ai_channel_dingtalk_webhook_url", "ai-channel");
        createConfigIfAbsent("ai.channel.dingtalk.secret", "", "config.desc.ai_channel_dingtalk_secret", "ai-channel");
        createConfigIfAbsent("ai.channel.dingtalk.client-id", "", "config.desc.ai_channel_dingtalk_client_id", "ai-channel");
        createConfigIfAbsent("ai.channel.dingtalk.client-secret", "", "config.desc.ai_channel_dingtalk_client_secret", "ai-channel");
        createConfigIfAbsent("ai.channel.dingtalk.push-targets", "", "config.desc.ai_channel_dingtalk_push_targets", "ai-channel");

        // Feishu webhook
        createConfigIfAbsent("ai.channel.feishu.enabled", "false", "config.desc.ai_channel_feishu_enabled", "ai-channel");
        createConfigIfAbsent("ai.channel.feishu.webhook-url", "", "config.desc.ai_channel_feishu_webhook_url", "ai-channel");
        createConfigIfAbsent("ai.channel.feishu.secret", "", "config.desc.ai_channel_feishu_secret", "ai-channel");
        createConfigIfAbsent("ai.channel.feishu.mode", "webhook", "config.desc.ai_channel_feishu_mode", "ai-channel");
        createConfigIfAbsent("ai.channel.feishu.app-id", "", "config.desc.ai_channel_feishu_app_id", "ai-channel");
        createConfigIfAbsent("ai.channel.feishu.app-secret", "", "config.desc.ai_channel_feishu_app_secret", "ai-channel");
        createConfigIfAbsent("ai.channel.feishu.push-targets", "", "config.desc.ai_channel_feishu_push_targets", "ai-channel");

        // Slack Webhook
        createConfigIfAbsent("ai.channel.slack.enabled", "false", "config.desc.ai_channel_slack_enabled", "ai-channel");
        createConfigIfAbsent("ai.channel.slack.webhook-url", "", "config.desc.ai_channel_slack_webhook_url", "ai-channel");
        createConfigIfAbsent("ai.channel.slack.bot-token", "", "config.desc.ai_channel_slack_bot_token", "ai-channel");

        // WeChat Work webhook
        createConfigIfAbsent("ai.channel.wechat-work.enabled", "false", "config.desc.ai_channel_wechat_work_enabled", "ai-channel");
        createConfigIfAbsent("ai.channel.wechat-work.webhook-url", "", "config.desc.ai_channel_wechat_work_webhook_url", "ai-channel");

        log.info("AI channel configs initialized");
    }

    private void initAiRiskConfigs() {
        createConfigIfAbsent("ai.risk.banned-commands", "[]", "config.desc.ai_risk_banned_commands", "ai-risk");
        createConfigIfAbsent("ai.risk.high-commands", "[]", "config.desc.ai_risk_high_commands", "ai-risk");
        createConfigIfAbsent("ai.risk.low-commands", "[]", "config.desc.ai_risk_low_commands", "ai-risk");
        createConfigIfAbsent("ai.risk.low-compound-commands", "[]", "config.desc.ai_risk_low_compound_commands", "ai-risk");
        log.info("AI risk configs initialized");
    }

    private void initAgenticDefaults() {
        createConfigIfAbsent("ai.context.chars-per-token", "3.0",
                "config.desc.ai_context_chars_per_token", "ai_context");
        createConfigIfAbsent("ai.context.response-reserve-ratio", "0.3",
                "config.desc.ai_context_response_reserve_ratio", "ai_context");
        createConfigIfAbsent("ai.context.tool-result-max-length", "3000",
                "config.desc.ai_context_tool_result_max_length", "ai_context");

        createConfigIfAbsent("ai.openai.context-window", "128000",
                "config.desc.ai_openai_context_window", "ai_context");
        createConfigIfAbsent("ai.anthropic.context-window", "200000",
                "config.desc.ai_anthropic_context_window", "ai_context");
        createConfigIfAbsent("ai.ollama.context-window", "8000",
                "config.desc.ai_ollama_context_window", "ai_context");
        createConfigIfAbsent("ai.gemini.context-window", "1000000",
                "config.desc.ai_gemini_context_window", "ai_context");
        createConfigIfAbsent("ai.github-copilot.context-window", "128000",
                "config.desc.ai_github_copilot_context_window", "ai_context");

        createConfigIfAbsent("ai.tool.output-max-lines", "200",
                "config.desc.ai_tool_output_max_lines", "ai_tool");

        createConfigIfAbsent("ai.iteration.persistence.enabled", "true",
                "config.desc.ai_iteration_persistence_enabled", "ai_iteration");
        createConfigIfAbsent("ai.iteration.persistence.retention-days", "30",
                "config.desc.ai_iteration_persistence_retention_days", "ai_iteration");
        createConfigIfAbsent("ai.iteration.persistence.max-per-session", "500",
                "config.desc.ai_iteration_persistence_max_per_session", "ai_iteration");

        log.info("Agentic defaults initialized");
    }

    private void initAgentDefinitions() {
        // Editable workspace identities live in system_config with code defaults, not agent_definition rows.
        // Resource binding still requires these two internal templates in both schema profiles.
        initResourceAgentTemplates();
        log.info("Agent definitions initialized");
    }

    private void initResourceAgentTemplates() {
        createAgentIfAbsent(ResourceAgentService.HOST_TEMPLATE_KEY, "Host resource assistant", "subagent",
                "[]", null, null,
                "You are a read-only host resource assistant. Use only the server-provided tools within the resource scope to look up information; do not execute commands or delegate tasks.",
                5, "Host resource chat template");

        createAgentIfAbsent(ResourceAgentService.CLUSTER_TEMPLATE_KEY, "Cluster resource assistant", "subagent",
                "[]", null, null,
                "You are a read-only cluster resource assistant. Use only the server-provided tools within the resource scope to look up information; do not execute commands or delegate tasks.",
                5, "Cluster resource chat template");

    }

    private void initMemoryAndSopConfigs() {
        // Memory
        createConfigIfAbsent("ai.memory.enabled", "true", "config.desc.ai_memory_enabled", "memory");
        createConfigIfAbsent("ai.memory.embedding-provider", "openai", "config.desc.ai_memory_embedding_provider", "memory");
        createConfigIfAbsent("ai.memory.embedding-model", "text-embedding-3-small", "config.desc.ai_memory_embedding_model", "memory");
        createConfigIfAbsent("ai.memory.max-results", "5", "config.desc.ai_memory_max_results", "memory");
        createConfigIfAbsent("ai.memory.similarity-threshold", "0.7", "config.desc.ai_memory_similarity_threshold", "memory");
        createConfigIfAbsent("ai.memory.retrieval-top-k", "5", "config.desc.ai_memory_retrieval_top_k", "memory");
        createConfigIfAbsent("ai.memory.token-budget-ratio", "0.15", "config.desc.ai_memory_token_budget_ratio", "memory");
        createConfigIfAbsent("ai.memory.vector-store-path", "data/memory-vectors.json", "config.desc.ai_memory_vector_store_path", "memory");

        // SOP
        createConfigIfAbsent("ai.sop.enabled", "true", "config.desc.ai_sop_enabled", "sop");
        createConfigIfAbsent("ai.sop.extraction-cron", "0 0 3 * * ?", "config.desc.ai_sop_extraction_cron", "sop");
        createConfigIfAbsent("ai.sop.confidence-threshold", "0.7", "config.desc.ai_sop_confidence_threshold", "sop");
        createConfigIfAbsent("ai.sop.min-success-count", "3", "config.desc.ai_sop_min_success_count", "sop");

        log.info("Memory and SOP configs initialized");
    }

    private void createAgentIfAbsent(String name, String displayName, String mode,
                                      String permissions, String modelProvider, String modelName,
                                      String systemPrompt, int maxIterations, String description) {
        if (agentDefinitionRepository.findByName(name).isEmpty()) {
            AgentDefinition agent = new AgentDefinition();
            agent.setName(name);
            agent.setDisplayName(displayName);
            agent.setMode(mode);
            agent.setPermissions(permissions);
            agent.setModelProvider(modelProvider);
            agent.setModelName(modelName);
            agent.setSystemPrompt(systemPrompt);
            agent.setMaxIterations(maxIterations);
            agent.setEnabled(true);
            agent.setDescription(description);
            agentDefinitionRepository.save(agent);
            log.info("Created agent definition: {}", name);
        }
    }
}
