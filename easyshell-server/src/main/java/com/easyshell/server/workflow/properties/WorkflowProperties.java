package com.easyshell.server.workflow.properties;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * Workflow engine settings under {@code easyshell.workflow} (design §11.3).
 *
 * <p>Defaults follow the design. This configuration omits features outside M1:
 * multi-instance execution, artifacts, and secrets.</p>
 */
@Data
@Component
@ConfigurationProperties(prefix = "easyshell.workflow")
public class WorkflowProperties {

    /** Master switch. When false, workflow routes and beans are not registered (§5.6). */
    private boolean enabled = true;

    private Engine engine = new Engine();

    private Approval approval = new Approval();

    private Value value = new Value();

    @Data
    public static class Engine {
        /** Global concurrent-run limit. Defaults to three; excess runs remain queued (§3.9). */
        private int maxConcurrentRuns = 3;

        /** Concurrent nodes per run, with the same default as ai.dag.max-concurrent-steps. */
        private int maxConcurrentNodes = 5;

        /** Concurrent jobs per agent; keep this below the agent-side limit of eight (§3.9, SF-4). */
        private int maxJobsPerAgent = 4;

        /** workflow-engine pool settings. */
        private int poolCore = 5;
        private int poolMax = 10;
        private int poolQueue = 50;

        /** Task polling interval with ±20% jitter (§3.13). */
        private int pollIntervalMs = 1000;

        /** Dedicated workflow-scheduler pool. Do not share the AI scheduler (SF-5). */
        private int schedulerPoolSize = 6;

        /** Fallback run timeout in seconds (§3.10). */
        private int defaultRunTimeoutSec = 3600;

        /** Default node timeout in seconds (§3.10). */
        private int defaultNodeTimeoutSec = 300;

        /** Heartbeat timeout in seconds for detecting an abandoned run. */
        private int heartbeatTimeoutSec = 120;

        /** Automatic takeover of unknown execution states has no durable ownership fence. Disabled by default. */
        private boolean automaticRecoveryEnabled = false;

        /** Persistent approval-resume delivery; does not authorize replay of unknown tasks. */
        private boolean durableResumeEnabled = true;

        /** Maximum run age in hours before abandonment. */
        private int maxRecoveryAgeHours = 6;

        /** Default retry count and base interval (§3.12). */
        private int retryMax = 0;
        private int retryIntervalSec = 5;

        /** WorkflowWatchdog scan interval in seconds. */
        private int watchdogIntervalSec = 30;

        /** WorkflowPendingWakeupScanner fallback scan interval in seconds (§3.8). */
        private int wakeupIntervalSec = 10;

        /** Minimum interval in seconds between triggers for the same workflow. */
        private int minTriggerIntervalSec = 30;
    }

    @Data
    public static class Approval {
        /** Exact intent confirmation is part of the default product; missing runtime key fails explicitly. */
        private boolean dispatchEnabled = true;
        /** Default approval timeout in seconds (§3.8). */
        private int defaultTimeoutSec = 86400;

        /** Timeout in seconds to prevent an indefinite wait. */
        private int maxWaitSeconds = 86400;

        /** Self-approval rule (S1): write an audit warning when decided_by equals started_by. */
        private boolean requireDifferentApprover = false;
    }

    @Data
    public static class Value {
        /** Hard limit on a single value, in characters (§2.10). */
        private int maxLength = 262144;

        /** Inline scalar threshold in UTF-8 bytes (§2.10). */
        private int inlineThreshold = 8192;

        /** Maximum complete variables_json snapshot size, in bytes (§3.7). */
        private int snapshotLimit = 524288;

        /** Value-policy character limit; independent of channel size limits (§2.4.4, N7-j). */
        private int policyMaxChars = 256;
    }
}
