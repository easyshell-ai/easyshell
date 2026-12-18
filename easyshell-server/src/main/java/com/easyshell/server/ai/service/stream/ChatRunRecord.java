package com.easyshell.server.ai.service.stream;

import com.easyshell.server.ai.service.AiChatRuns;

/** A recovery fact, never an executable request. No provider inputs or execution factory are stored. */
public record ChatRunRecord(AiChatRuns.Snapshot snapshot, boolean finished) {
    public ChatRunRecord {
        // FAILED can describe a live source error or a committed terminal failure.
        // On every read path, including finalized message projections, trust the column.
        if (snapshot.finalized() != finished) {
            snapshot = new AiChatRuns.Snapshot(snapshot.runId(), snapshot.sessionId(), snapshot.status(),
                    snapshot.oldestSequence(), snapshot.latestSequence(), snapshot.content(),
                    snapshot.contentTruncated(), snapshot.events(), snapshot.recoveryScope(),
                    snapshot.assistantMessageId(), finished, snapshot.presentationEvents(), snapshot.error(), snapshot.errorCode());
        }
    }
}
