package com.easyshell.server.ai.team.runtime.facts;

import com.easyshell.server.ai.team.execution.ModelScopeCodec;
import com.easyshell.server.ai.team.execution.TeamExecutionTypes.BoundReadScope;
import com.easyshell.server.ai.team.execution.contract.*;
import com.easyshell.server.ai.team.service.TeamAdmissionContext;
import org.springframework.transaction.*;
import org.springframework.transaction.support.TransactionTemplate;
import java.util.Objects;

/** Root pre-insert capture adapter. Uses caller's preacquired resource scope, never resolves a new one. */
public final class RuntimeInitialStateCapture implements InitialStateCapture {
    private final BoundFactsCollector collector;
    private final RuntimeBoundModelScopeCodec codec;
    private final TransactionTemplate mandatory;
    public RuntimeInitialStateCapture(BoundFactsCollector collector, RuntimeBoundModelScopeCodec codec,
                                     PlatformTransactionManager transactions) {
        this.collector = Objects.requireNonNull(collector); this.codec = Objects.requireNonNull(codec);
        mandatory = new TransactionTemplate(Objects.requireNonNull(transactions));
        mandatory.setPropagationBehavior(TransactionDefinition.PROPAGATION_MANDATORY);
    }
    @Override public InitialState captureInitialState(AdmissionSource source, TeamAdmissionContext context) {
        return mandatory.execute(status -> {
            check(source != null && context instanceof TeamAdmissionContext.Bound);
            var pre = ((TeamAdmissionContext.Bound) context).preacquiredScope();
            check(Long.toString(pre.userId()).equals(source.initiator().userId())
                    && Objects.equals(pre.sourceIp(), source.initiator().sourceIp()));
            var capture = collector.capture(new BoundFactsCollector.Request(source.root(), pre.userId(), pre.sourceIp(),
                    pre.resourceAgentId(), source.sourceMessageId(), pre));
            check(capture.scope().work().equals(source.root()) && capture.scope().root().equals(source.root())
                    && capture.scope().authorizationScope().equals(pre) && capture.sourceMessageId() == source.sourceMessageId()
                    && capture.sourceMessageSeq() == source.sourceMessageSeq()
                    && java.util.UUID.nameUUIDFromBytes(("team-root:" + source.root().sessionId() + ":" + source.receptionOperationId())
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString().equals(source.root().workItemId()));
            var s = capture.scope();
            String encoded = codec.encodeBound(s, capture.asCaptureRef());
            var document = VerifiedScopeDocument.verify(encoded, new ModelScopeCodec.Expected(s.snapshotId(), 2,
                    s.capabilityDigest(), s.capturedAt(), source.root().sessionId(), source.initiator(), pre.resourceAgentId()), codec);
            check(document.scope() instanceof BoundReadScope);
            return new InitialState.Bound((BoundReadScope) document.scope(), document, capture);
        });
    }
    private static void check(boolean ok) { if (!ok) throw new IllegalArgumentException("INVALID_BOUND_INITIAL_STATE"); }
}
