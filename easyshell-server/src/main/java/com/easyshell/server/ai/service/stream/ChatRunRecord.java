package com.easyshell.server.ai.service.stream;

import com.easyshell.server.ai.service.AiChatRuns;

/** A recovery fact, never an executable request. No provider inputs or execution factory are stored. */
public record ChatRunRecord(AiChatRuns.Snapshot snapshot, boolean finished) {}
