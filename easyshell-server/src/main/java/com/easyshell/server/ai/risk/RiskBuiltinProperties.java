package com.easyshell.server.ai.risk;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/** Optional deployment override for the built-in risk corpus; empty lists keep code defaults. */
@Getter
@Setter
@Component
@ConfigurationProperties(prefix = "easyshell.risk.builtin")
public class RiskBuiltinProperties {
    private List<String> bannedCommands = new ArrayList<>();
    private List<String> highCommands = new ArrayList<>();
    private List<String> lowCommands = new ArrayList<>();
    private List<String> lowCompoundCommands = new ArrayList<>();

    public boolean configured() {
        return !bannedCommands.isEmpty() || !highCommands.isEmpty()
                || !lowCommands.isEmpty() || !lowCompoundCommands.isEmpty();
    }
}
