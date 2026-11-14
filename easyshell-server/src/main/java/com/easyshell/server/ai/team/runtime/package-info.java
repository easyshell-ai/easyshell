/**
 * Default-off, inert runtime bridges. Main owns conditional bean registration and bounded DB backlog.
 *
 * <p>Integration order: USER append -> execution.admitWork -> TeamRuntimeInputs.capture(work, messageId)
 * -> reception APPLIED, all in the same session-locked write transaction. A failed capture MUST roll
 * back the whole apply transaction. No service enqueue hook, SSE trigger or global orchestrator.
 * Existing legacy conversion is not supported; main must only expose new global team creation.
 *
 * <p>ModelInputs.bind runs before first Call INSERT, verifies persisted input and returns its ID.
 * State owner assigns Call.modelInputId and inserts under its existing locks/fence/budget checks.
 * prepare/resolve own short read transactions, load only the admitted immutable snapshot, and never
 * construct a model or resolve credentials. Callers must invoke the fixed-only adapter outside TX.
 * Live identity/status checks remain required; mutable latest config/template is never substituted.
 *
 * <p>FixedModelConfiguration and its digest are model-owned. Runtime exclusively owns inputDigest:
 * SHA-256 of its explicit ordered JSON array, including immutable input JSON and configDigest.
 * Store config JSON contains only nonsecret configuration and opaque credential reference/version;
 * it must never include raw credentials, a credential hash, private original prompts or process_data.
 * RuntimeTrustedCatalog is a trusted local boundary: configuration/counter must be verified for the
 * exact model/protocol. inputTokenCount is an upper bound including framing, not provider usage.
 * Unknown counter/config/credential version has no fallback. No production in-memory store exists.
 *
 * <p>No Gradle or provider was invoked for this lane. Unit test sources establish intended boundaries
 * only after main runs them; real MySQL rollback/locking/restart and serialized provider cap tests
 * remain required before enabling execution. Caller locks, new-session provenance, backlog and
 * credential-version writer coverage are integration obligations, not claims made by these bridges.
 */
package com.easyshell.server.ai.team.runtime;
