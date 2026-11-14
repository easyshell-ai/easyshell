package com.easyshell.server.ai.team.execution.contract;

import java.util.Objects;
import com.easyshell.server.ai.team.execution.TeamExecutionTypes.*;

public sealed interface InitialState permits InitialState.Global, InitialState.Bound {
    ModelScope scope();
    VerifiedScopeDocument scopeDocument();

    record Global(NoResourceScope scope, VerifiedScopeDocument scopeDocument) implements InitialState {
        public Global { requireDocument(scope, scopeDocument); }
    }
    /** BoundCapture is the existing facts contract moved here by its owner, never a second model. */
    record Bound(BoundReadScope scope, VerifiedScopeDocument scopeDocument, BoundCapture capture) implements InitialState {
        public Bound { requireDocument(scope, scopeDocument); Objects.requireNonNull(capture); }
    }
    private static void requireDocument(ModelScope scope, VerifiedScopeDocument document) {
        Objects.requireNonNull(scope); Objects.requireNonNull(document);
        if (!scope.equals(document.scope())) throw new IllegalArgumentException("SCOPE_DOCUMENT_MISMATCH");
    }
}
