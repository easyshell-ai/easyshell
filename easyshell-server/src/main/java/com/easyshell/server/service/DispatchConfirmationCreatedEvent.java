package com.easyshell.server.service;

/** A new personal confirmation exists; listeners run only after the admission transaction commits. */
public record DispatchConfirmationCreatedEvent(String pendingTaskId, Long userId,
                                               String riskLevel, String source) { }
