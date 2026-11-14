package com.easyshell.server.ai.team.model;

/**
 * Must atomically validate the exact server-issued reference/version before decrypting.
 * Missing, rotated or unsupported references fail closed. Returned secret is transient only;
 * implementations must not log it, put it in exceptions, snapshots or configuration digests.
 */
@FunctionalInterface
public interface CredentialResolver {
    String resolveExact(CredentialReference expected);
}
