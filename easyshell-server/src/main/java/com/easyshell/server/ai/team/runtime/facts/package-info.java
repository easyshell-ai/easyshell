/**
 * B4 capture-only contract, inert until explicitly wired. Scope schema=2, facts schema=1;
 * the caller's future input schema=3 integration is not implemented by this package.
 *
 * <p>Accepted lock order: existing session -> topic -> resource parent -> sorted host ledgers ->
 * reception/gate/root. Caller owns session/topic locks and uses the same transaction manager.
 * Collector uses MANDATORY writable READ_COMMITTED and the resource owner's same-connection API.
 * All scope revalidation is delegated; never use the independent REQUIRES_NEW read-scope method.
 *
 * <p>Construction: CurrentTransactionBoundResources(ResourceAgentService), factory.transactionalReader(users,
 * resources), and new ScopedToolOutput(mapper, filter). No alternative output filter is provided.
 * Root/source provenance is checked before reads. Only current USER text is captured; no history query.
 * Inventory is read once, stats derive from it; optional cluster detail is a second typed read.
 * Profile has no tags/tools/discovery, max 128 hosts, 1024 characters per inventory/cluster field,
 * 64 KiB encoded model facts and a 5-second elapsed acceptance deadline. Over-limit captures fail;
 * there is no truncation or claim that the elapsed check interrupts a blocked database query.
 *
 * <p>BoundScopeSnapshot is internal authorization data, never model input. Only FrozenBoundFacts
 * and filtered currentUserText are model-visible. Identifier changes caused by structured masking
 * are rejected rather than reused as authorization. Children fully inherit capability content,
 * digest and capture, with explicit new snapshot/parent references. No persistence, bean registration,
 * permit change, model call or migration is performed here. Main must execute real transaction,
 * masking, ABA/version and schema-3 integration tests before activation.
 */
package com.easyshell.server.ai.team.runtime.facts;
