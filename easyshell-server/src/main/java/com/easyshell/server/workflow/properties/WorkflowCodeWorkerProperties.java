package com.easyshell.server.workflow.properties;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;

/** Deployment-owned settings; never populate these from workflow/node configuration. */
@Getter
@Setter
@ConfigurationProperties(prefix = "easyshell.workflow.code-worker")
public class WorkflowCodeWorkerProperties {
    private boolean enabled = false;
    /** Explicit deployment choice: hardened (mTLS) or lite (private HTTP with file token). */
    private String backend = "hardened";
    /** Deployment-owned origin, never workflow supplied. Lite trusts the exact Compose service
     * name easyshell-code-sandbox or private/loopback IP literals; no arbitrary HTTP DNS names. */
    private String endpoint;
    /** Absolute regular secret file, used only by the lite backend. */
    private String apiKeyFile;
    /** Lite client admission bounds; runtime admission is independently bounded. */
    private int concurrency = 2;
    private int queueCapacity = 8;
    /** Absolute, trusted local PKCS12 file paths, outside task-controlled storage. */
    private String clientKeyStore;
    private String trustStore;
    /** Task phase budget including startup and response; health has a separate bounded 10s phase. */
    private int requestTimeoutMs = 25_000;
}
