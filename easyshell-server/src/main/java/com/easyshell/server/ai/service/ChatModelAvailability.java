package com.easyshell.server.ai.service;

import com.easyshell.server.service.SettingCatalog;
import org.springframework.jdbc.core.JdbcTemplate;

/** Shared local checks for explicit plan and investigation models. Defaults resolve at execution. */
public final class ChatModelAvailability {
    private ChatModelAvailability() {}

    public static boolean available(JdbcTemplate jdbc, String provider, String model, boolean lock) {
        if (jdbc == null || provider == null || model == null || model.isBlank()) return false;
        if (jdbc.queryForList("SELECT config_value FROM system_config WHERE config_key='ai.enabled'", String.class)
                        .stream().anyMatch("false"::equalsIgnoreCase)) {
            return false;
        }

        // Recheck exact spelling under the admission locks even on case-insensitive databases.
        // Credentials never leave the database.
        String suffix = lock ? " FOR UPDATE" : "";
        if (provider.startsWith("conn_")) {
            return jdbc.query("""
                    SELECT c.id,m.model_id,m.params_json,m.capabilities_json FROM ai_provider_connection c
                    JOIN ai_provider_model m ON m.connection_id=c.id
                    WHERE c.id=? AND m.model_id=? AND c.enabled=TRUE AND c.archived_at IS NULL
                      AND m.enabled=TRUE AND m.missing=FALSE
                      AND (c.auth_type='NONE'
                           OR (c.auth_type='API_KEY' AND NULLIF(TRIM(c.credential_ciphertext),'') IS NOT NULL)
                           OR (c.auth_type='COPILOT_OAUTH' AND EXISTS (SELECT 1 FROM system_config
                               WHERE config_key='ai.github-copilot.oauth-token' AND NULLIF(TRIM(config_value),'') IS NOT NULL)))
                    """ + suffix, (rs, n) -> provider.equals(rs.getString(1)) && model.equals(rs.getString(2))
                            && ModelCapabilities.permitsChat(rs.getString(3), rs.getString(4)),
                    provider, model).contains(true);
        }
        // The runtime resolver returns null for legacy aliases even if nothing is configured.
        if (!SettingCatalog.PROVIDERS.contains(provider)) return false;
        String prefix = "ai." + provider + ".";
        String setting = switch (provider) {
            case "github-copilot" -> "oauth-token";
            case "ollama" -> "base-url";
            default -> "api-key";
        };
        return jdbc.queryForList("""
                SELECT m.config_value FROM system_config m JOIN system_config p ON p.config_key=?
                WHERE m.config_key=? AND NULLIF(TRIM(p.config_value),'') IS NOT NULL
                  AND NOT EXISTS (SELECT 1 FROM ai_provider_connection WHERE enabled=TRUE AND archived_at IS NULL)
                """ + suffix, String.class, prefix + setting, prefix + "model").contains(model);
    }
}
