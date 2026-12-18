package com.easyshell.server.service.impl;

import com.easyshell.server.ai.config.AiConfigRefreshService;
import com.easyshell.server.ai.config.PromptSettings;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.dto.SystemConfigRequest;
import com.easyshell.server.model.entity.SystemConfig;
import com.easyshell.server.model.vo.SystemConfigVO;
import com.easyshell.server.repository.SystemConfigRepository;
import com.easyshell.server.service.SystemConfigService;
import com.easyshell.server.service.AgentConfigService;
import com.easyshell.server.service.SettingCatalog;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

@Service
@RequiredArgsConstructor
public class SystemConfigServiceImpl implements SystemConfigService {

    private final SystemConfigRepository systemConfigRepository;
    private final AiConfigRefreshService aiConfigRefreshService;
    private final com.easyshell.server.ai.security.SensitiveDataFilter sensitiveDataFilter =
            new com.easyshell.server.ai.security.SensitiveDataFilter();

    @Override
    public List<SystemConfigVO> findAll() {
        List<SystemConfigVO> rows = systemConfigRepository.findAll().stream()
                .map(this::toVO)
                .collect(java.util.stream.Collectors.toCollection(java.util.ArrayList::new));
        java.util.Set<String> present = rows.stream().map(SystemConfigVO::getConfigKey)
                .collect(java.util.stream.Collectors.toSet());
        // The catalog, not the accident of an existing database row, decides what is editable.
        // Defaults are materialised only for the generic/advanced owners; AI, channels and
        // security keep their own dedicated pages and contracts.
        for (var definition : SettingCatalog.definitions()) {
            if (present.contains(definition.key()) || definition.secret()
                    || !"SUPPORTED".equals(definition.supportStatus())
                    || definition.defaultValue() == null
                    || !java.util.Set.of("system", "advanced").contains(definition.ownerPage())) continue;
            rows.add(SystemConfigVO.builder()
                    .id(0L)
                    .configKey(definition.key())
                    .configValue(definition.defaultValue())
                    .description(definition.descriptionKey())
                    .configGroup(definition.ownerPage())
                    .build());
        }
        return rows;
    }

    @Override
    public SystemConfigVO findByKey(String configKey) {
        SystemConfig config = systemConfigRepository.findByConfigKey(configKey)
                .orElseThrow(() -> new BusinessException(404, "配置项不存在: " + configKey));
        return toVO(config);
    }

    @Override
    public List<SystemConfigVO> findByGroup(String configGroup) {
        return systemConfigRepository.findByConfigGroup(configGroup).stream()
                .map(this::toVO)
                .toList();
    }

    @Override
    @Transactional
    public SystemConfigVO save(SystemConfigRequest request) {
        SettingCatalog.requireGenericWrite(request.getConfigKey(), request.getConfigValue());
        rejectUnsupportedModelOption(request.getConfigKey());
        rejectMaskedSecret(request);
        SystemConfig config = systemConfigRepository.findByConfigKey(request.getConfigKey())
                .orElse(null);

        if (config != null) {
            config.setConfigValue(request.getConfigValue());
            if (request.getDescription() != null) {
                config.setDescription(request.getDescription());
            }
            if (request.getConfigGroup() != null) {
                config.setConfigGroup(request.getConfigGroup());
            }
        } else {
            config = new SystemConfig();
            config.setConfigKey(request.getConfigKey());
            config.setConfigValue(request.getConfigValue());
            config.setDescription(request.getDescription());
            config.setConfigGroup(request.getConfigGroup());
        }

        config = systemConfigRepository.save(config);
        
        refreshAfterCommit(request.getConfigKey());
        
        return toVO(config);
    }

    @Override
    @Transactional
    public SystemConfigVO update(Long id, SystemConfigRequest request) {
        SystemConfig config = systemConfigRepository.findById(id)
                .orElseThrow(() -> new BusinessException(404, "配置项不存在"));

        SettingCatalog.requireGenericWrite(config.getConfigKey(), null);
        SettingCatalog.requireGenericWrite(request.getConfigKey(), request.getConfigValue());
        rejectUnsupportedModelOption(request.getConfigKey());
        if (!config.getConfigKey().equals(request.getConfigKey())) {
            throw new BusinessException(400, "Setting keys cannot be renamed");
        }
        rejectMaskedSecret(request);

        config.setConfigKey(request.getConfigKey());
        config.setConfigValue(request.getConfigValue());
        if (request.getDescription() != null) {
            config.setDescription(request.getDescription());
        }
        if (request.getConfigGroup() != null) {
            config.setConfigGroup(request.getConfigGroup());
        }

        config = systemConfigRepository.save(config);
        
        refreshAfterCommit(request.getConfigKey());
        
        return toVO(config);
    }

    @Override
    @Transactional
    public void delete(Long id) {
        SystemConfig config = systemConfigRepository.findById(id)
                .orElseThrow(() -> new BusinessException(404, "配置项不存在"));
        SettingCatalog.requireGenericWrite(config.getConfigKey(), null);
        systemConfigRepository.deleteById(id);
        refreshAfterCommit(config.getConfigKey());
    }

    @Override
    public Map<String, String> getAgentConfig() {
        Map<String, String> configMap = new HashMap<>();
        systemConfigRepository.findByConfigKey(AgentConfigService.KEY_HEARTBEAT)
                .ifPresent(config -> configMap.put(AgentConfigService.KEY_HEARTBEAT, config.getConfigValue()));
        return configMap;
    }

    private SystemConfigVO toVO(SystemConfig config) {
        return SystemConfigVO.builder()
                .id(config.getId())
                .configKey(config.getConfigKey())
                .configValue(displayValue(config))
                .description(config.getDescription())
                .configGroup(config.getConfigGroup())
                .updatedAt(config.getUpdatedAt())
                .build();
    }

    private String displayValue(SystemConfig config) {
        String key = config.getConfigKey();
        if (PromptSettings.promptKey(key)) return PromptSettings.display(config);
        boolean secret = SettingCatalog.known(key) ? SettingCatalog.secret(key) : sensitiveDataFilter.isSensitiveField(key);
        String value = config.getConfigValue();
        return secret && value != null && !value.isEmpty() ? "***" : value;
    }

    private void rejectMaskedSecret(SystemConfigRequest request) {
        if (sensitiveDataFilter.isSensitiveField(request.getConfigKey())
                && "***".equals(request.getConfigValue())) {
            throw new BusinessException(400, "Enter a new secret value; the masked placeholder cannot be saved");
        }
    }

    private void rejectUnsupportedModelOption(String key) {
        if (!java.util.Set.of("ai.github-copilot.temperature", "ai.github-copilot.top-p").contains(key)) return;
        String model = systemConfigRepository.findByConfigKey("ai.github-copilot.model")
                .map(SystemConfig::getConfigValue).orElse("gpt-4o");
        if (com.easyshell.server.ai.service.ChatModelFactory.requiresResponsesApi(model)
                || com.easyshell.server.ai.service.ChatModelFactory.isCopilotReasoningModel(model)) {
            throw new BusinessException(400, key + ": sampling is not supported by the selected Copilot model");
        }
    }

    private void refreshAfterCommit(String key) {
        if (org.springframework.transaction.support.TransactionSynchronizationManager.isSynchronizationActive()) {
            org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
                    new org.springframework.transaction.support.TransactionSynchronization() {
                        @Override public void afterCommit() { aiConfigRefreshService.onConfigChanged(key); }
                    });
        } else {
            aiConfigRefreshService.onConfigChanged(key);
        }
    }
}
