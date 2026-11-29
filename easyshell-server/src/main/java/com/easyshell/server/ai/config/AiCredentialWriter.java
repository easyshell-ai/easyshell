package com.easyshell.server.ai.config;

import com.easyshell.server.model.entity.SystemConfig;
import com.easyshell.server.repository.SystemConfigRepository;
import com.easyshell.server.util.CryptoUtils;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Configuration writes share the caller's configuration/audit transaction. */
@Service
@RequiredArgsConstructor
public class AiCredentialWriter {
    public static final String OPENAI_KEY = "ai.openai.api-key";
    private final SystemConfigRepository configs;
    private final CryptoUtils crypto;

    @Transactional(propagation = Propagation.MANDATORY)
    public void writeOpenAiKey(String plaintext) {
        if (plaintext == null || "***".equals(plaintext)) return;
        SystemConfig config = configs.findByConfigKey(OPENAI_KEY).orElseGet(() -> {
            SystemConfig created = new SystemConfig();
            created.setConfigKey(OPENAI_KEY);
            created.setConfigGroup("ai");
            return created;
        });
        config.setConfigValue(plaintext.isEmpty() ? "" : crypto.encrypt(plaintext));
        configs.save(config);
    }
}
