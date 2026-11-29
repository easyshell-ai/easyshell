package com.easyshell.server.ai.service;

/**
 * Published after a durable continuation row is committed. Backend auto-approval must act only
 * after this point: approving a dispatch confirmation before the risk suspension exists leaves
 * the run without a continuation and hands the model a stale WAITING_CONFIRMATION result.
 */
public record ChatContinuationWaitingEvent(String sessionId, Long userId, String waitKind, String waitRef) { }
