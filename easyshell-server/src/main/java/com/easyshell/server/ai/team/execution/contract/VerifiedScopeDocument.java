package com.easyshell.server.ai.team.execution.contract;

import com.easyshell.server.ai.team.execution.ModelScopeCodec;
import com.easyshell.server.ai.team.execution.TeamExecutionTypes.ModelScope;
import java.util.Objects;

/** No raw-JSON constructor. The shared strict codec is the sole document validation authority. */
public final class VerifiedScopeDocument {
    private final String json;
    private final ModelScope scope;
    private VerifiedScopeDocument(String json, ModelScope scope) { this.json = json; this.scope = scope; }
    public static VerifiedScopeDocument verify(String json, ModelScopeCodec.Expected expected, ModelScopeCodec codec) {
        Objects.requireNonNull(json); Objects.requireNonNull(expected); Objects.requireNonNull(codec);
        ModelScope scope = Objects.requireNonNull(codec.decodeAndVerify(json, expected));
        if (!scope.snapshotId().equals(expected.snapshotId()) || scope.schemaVersion() != expected.schemaVersion()
                || !scope.digest().equals(expected.digest()) || !scope.capturedAt().equals(expected.capturedAt())
                || !scope.sessionId().equals(expected.sessionId()) || !scope.initiator().equals(expected.initiator()))
            throw new IllegalArgumentException("SCOPE_DOCUMENT_MISMATCH");
        if (scope instanceof com.easyshell.server.ai.team.execution.TeamExecutionTypes.BoundReadScope bound
                ? !Objects.equals(bound.bindingResourceAgentId(),expected.bindingResourceAgentId())
                : expected.bindingResourceAgentId()!=null)
            throw new IllegalArgumentException("SCOPE_DOCUMENT_MISMATCH");
        return new VerifiedScopeDocument(json, scope);
    }
    public String json() { return json; }
    public ModelScope scope() { return scope; }
}
