/**
 * Deployment-only, default-off single-MODEL wiring. Both easyshell.ai.team.enabled and
 * easyshell.ai.team.execution.enabled must be true. Otherwise this configuration creates
 * no runtime beans, threads, candidates or metadata queries and does not parse model settings.
 * Existing service/store components remain owned by component scanning.
 *
 * <p>Required execution properties: provider=openai, model (exact, no default alias), base-url,
 * chat-completions-path, credential-reference, credential-version, counter-id, counter-models
 * (comma-separated exact allowlist), worker-id. Numeric limits/timeouts are bounded in the
 * immutable TeamRuntimeSettings snapshot. No mutable legacy model defaults are read.
 * Only OpenAI Chat Completions with the fixed factory and no tools is wired.
 *
 * <p>No production TokenCounter bean exists here. Activation requires exactly one deployment-trusted
 * RuntimeTrustedCatalog.TokenCounter bean whose id matches counter-id. Its provider/model/protocol
 * framing/context-window proof is the supplying deployment's obligation; configuration allowlisting
 * alone is not such proof. Tests use an exact synthetic endpoint/model counter, never a production
 * UTF-8-byte heuristic. Until a qualified production counter exists production activation fails.
 * Credential readiness reads metadata only; actual secret resolution stays in CredentialResolver.
 *
 * <p>One worker, separate execution and maintenance schedulers, single-thread zero-queue execution
 * and cancellation lanes. These are local process bounds, not cluster-wide concurrency guarantees.
 * Shutdown requests worker stop before stopping schedules, retries rejected cancellation submission
 * at short bounded intervals while keeping its lane open, then shares one deadline across all
 * lanes. It does not assert actual callback/provider exit. The worker retains its own slot until
 * actual exit/quiescence. Lifecycle restart in the same application context is unsupported.
 * Consultation is a mutually exclusive branch activated only by easyshell.ai.team.consultation.enabled=true
 * with both model/team switches true. It requires explicit positive operations-tokens, security-tokens,
 * summary-tokens under the consultation prefix. The branch holds SINGLE delegates internally and exposes
 * only the phase-aware input ports, mode-aware admission, worker qualification and full eleven-argument
 * worker with durable consultation expiry. ROOT_ONLY is the unchanged default. No production counter
 * or automatic consultation activation is supplied.
 * API conversation qualification delegates to runtime's central policy; platform execution remains
 * disabled in the service-owned public projection for this MODEL-only slice.
 *
 * <p>Config tests are source-only pending main's serial Gradle run. HTTP tests use only loopback
 * synthetic credentials/providers; they do not establish MySQL concurrency or full send-to-ledger
 * integration evidence. No actual provider or application server was started by this lane.
 */
package com.easyshell.server.ai.team.config;
