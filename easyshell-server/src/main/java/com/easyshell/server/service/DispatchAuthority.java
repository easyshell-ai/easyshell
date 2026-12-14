package com.easyshell.server.service;

/**
 * Dispatch authority for the {@code TaskService.createAndDispatch} risk gate (B1-b / C-3).
 *
 * <p>Version 1.1.2 used a request-bindable {@code riskCleared} flag to represent
 * upstream authorization. This enum replaces that flag:</p>
 * <ul>
 *   <li>Only allowlisted server callers may pass authority; never bind it from a request body.</li>
 *   <li>The enum declares intent; {@link DispatchEvidenceVerifier} verifies authority before dispatch.</li>
 *   <li>No authority can exempt a BANNED script.</li>
 * </ul>
 * {@code DispatchAuthorityArchTest} pins which classes may reference this enum.
 * Update that test explicitly when adding a caller.
 */
public enum DispatchAuthority {

    /** Explicit confirmation of the user's final intent, or exact workflow confirmation. Bind target generations and expiry, then consume once in the transaction. */
    HUMAN_APPROVED,

    /** Built-in read-only probe. The script must match the built-in constant byte for byte, verified by SHA-256. */
    BUILTIN_READONLY_SCRIPT,

    /** User-created scheduled inspection. The original evidence contract required an ai_scheduled_task row whose createdBy matched the dispatching user. BANNED scripts are never exempt. */
    USER_SCHEDULED_TASK,

    /** Monitoring shell explicitly enabled by the user and bound to script hash, targets, and generations. BANNED scripts are never exempt. */
    MONITOR_PROBE,

    /** A previous verified repair and a live, exact host-specific authorization. */
    AI_OPS_REUSE
}
