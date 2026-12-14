package com.easyshell.server.ai.ops.repair;

import com.easyshell.server.service.DispatchAuthority;
import com.easyshell.server.service.DispatchEvidenceVerifier;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Component
@RequiredArgsConstructor
class AiOpsRepairReuseVerifier implements DispatchEvidenceVerifier {
    static final String PREFIX = "ai_ops_repair:";
    private final AiOpsRepairService repairs;

    private record Prepared(String ref, AiOpsRepairStore.Attempt attempt, TransactionSynchronization marker)
            implements PreparedEvidence {}

    @Override
    public DispatchAuthority supports() {
        return DispatchAuthority.AI_OPS_REUSE;
    }

    @Override
    public boolean acceptsEvidence(String ref) {
        return ref != null && ref.matches(PREFIX + "[1-9][0-9]{0,17}");
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public PreparedEvidence prepare(String ref, Long actor) {
        if (!acceptsEvidence(ref)) return null;
        var attempt = repairs.prepareReuse(Long.parseLong(ref.substring(PREFIX.length())), actor);
        var marker = new TransactionSynchronization() {};
        TransactionSynchronizationManager.registerSynchronization(marker);
        return new Prepared(ref, attempt, marker);
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public String verifyAndConsume(PreparedEvidence prepared, String ref, DispatchContext context) {
        if (!(prepared instanceof Prepared exact) || !exact.ref().equals(ref)
                || !TransactionSynchronizationManager.getSynchronizations().contains(exact.marker())) return null;
        return repairs.consumeReuse(exact.attempt(), context);
    }

    @Override
    public String verify(String ref, String script, Long actor) {
        return null;
    }
}
