package com.easyshell.server.service;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.repository.SetupStateRepository;
import com.easyshell.server.repository.UserRefreshGenerationRepository;
import com.easyshell.server.repository.UserRepository;
import com.easyshell.server.repository.AgentRepository;
import com.easyshell.server.model.entity.SystemConfig;
import com.easyshell.server.repository.SystemConfigRepository;
import com.easyshell.server.security.SetupTokenVerifier;
import lombok.RequiredArgsConstructor;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class SetupService {
    private final SetupStateRepository state;
    private final UserRepository users;
    private final UserRefreshGenerationRepository generations;
    private final PasswordEncoder passwords;
    private final AuditLogService audit;
    private final HostIdentityService hostIdentities;
    private final AgentRepository agents;
    private final SystemConfigRepository configs;
    private final SetupTokenVerifier setupTokens;

    public boolean isInitialized() {
        return state.isInitialized();
    }

    @Transactional
    public void initializeIdentityState() {
        state.lock();
        // An uncertain/legacy database is never converted into an open installer.
        if (!state.isInitialized() && state.hasAnyUser()) state.complete();
        state.initializeMissingGenerations();
        hostIdentities.initializeExisting(agents.findAll().stream().map(agent -> agent.getId()).toList());
    }

    @Transactional
    public void complete(String suppliedToken, String username, String password, String email, String externalUrl, String ip) {
        if (state.lock()) throw new BusinessException(409, "系统已完成初始化，请登录");
        if (!setupTokens.isConfigured()) {
            throw new BusinessException(503, "尚未配置初始化凭据，请部署者设置 EASYSHELL_SETUP_TOKEN 后重试");
        }
        if (!setupTokens.matches(suppliedToken)) {
            throw new BusinessException(403, "初始化凭据无效");
        }
        if (state.hasAnyUser()) throw new BusinessException(409, "已有账号，禁止重新初始化，请联系部署者");
        boolean hasExternalUrl = externalUrl != null && !externalUrl.isBlank();
        if (hasExternalUrl) validateExternalUrl(externalUrl);
        User user = new User();
        user.setUsername(username);
        user.setPassword(passwords.encode(password));
        user.setEmail(email);
        user.setRole("viewer"); // Legacy storage only; no business capability distinction.
        user.setStatus(1);
        user = users.saveAndFlush(user);
        generations.initialize(user.getId());
        audit.logSync(user.getId(), user.getUsername(), "SETUP_COMPLETE", "user",
                user.getId().toString(), null, ip, "success");
        if (hasExternalUrl) {
            SystemConfig config = configs.findByConfigKey("server.external-url").orElseGet(SystemConfig::new);
            config.setConfigKey("server.external-url");
            String normalizedExternalUrl = externalUrl.trim();
            while (normalizedExternalUrl.endsWith("/")) {
                normalizedExternalUrl = normalizedExternalUrl.substring(0, normalizedExternalUrl.length() - 1);
            }
            config.setConfigValue(normalizedExternalUrl);
            config.setConfigGroup("server");
            config.setDescription("Public URL used by agents and installation links");
            configs.save(config);
        }
        state.complete();
    }

    private void validateExternalUrl(String value) {
        try {
            java.net.URI uri = java.net.URI.create(value == null ? "" : value.trim());
            if (uri.getHost() == null || uri.getUserInfo() != null || uri.getQuery() != null
                    || uri.getFragment() != null || (uri.getPath() != null && !uri.getPath().isEmpty())
                    || !java.util.Set.of("http", "https").contains(uri.getScheme())) throw new IllegalArgumentException();
        } catch (Exception e) { throw new BusinessException(400, "初始化公开 URL 无效"); }
    }
}
