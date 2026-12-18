package com.easyshell.server.model.dto;

import com.easyshell.server.ai.resource.ResourceScope;

import java.util.List;
import java.util.Objects;

/** Internal server-created reference. Never bind from HTTP or model tool arguments. */
public record DispatchSource(Type type, String id, String callId, String sourceIp) {
    public enum Type { CHAT_SESSION, TEAM_WORK }

    /** The caller's frozen expectation. Only the dispatch service can qualify it. */
    public record Selection(DispatchSource source, List<ResourceScope> proofs, DispatchProvenance.Incident incident) {
        public Selection {
            Objects.requireNonNull(source);
            proofs = List.copyOf(proofs);
        }
    }

    public DispatchSource {
        if (type == null || id == null || id.isBlank() || id.length() > 64
                || (type == Type.TEAM_WORK && (callId == null || callId.isBlank() || callId.length() > 64))
                || (type == Type.CHAT_SESSION && callId != null)
                || (sourceIp != null && sourceIp.length() > 128)) {
            throw new IllegalArgumentException("Invalid dispatch source");
        }
    }

    public static DispatchSource teamWork(String workId, String callId, String sourceIp) {
        return new DispatchSource(Type.TEAM_WORK, workId, callId, sourceIp);
    }

    public static DispatchSource chatSession(String sessionId, String sourceIp) {
        return new DispatchSource(Type.CHAT_SESSION, sessionId, null, sourceIp);
    }
}
