package com.easyshell.server.service;

import com.easyshell.server.model.dto.TaskTargetSnapshot;

import java.util.List;

/**
 * Evidence verifier for {@link DispatchAuthority}.
 *
 * <p>Every authority requires verifiable evidence. The owning module supplies its
 * verifier, for example AI for built-in scripts and scheduled tasks.
 * {@code TaskServiceImpl} depends on this interface rather than AI repositories.
 * If {@link #verify} returns {@code null}, the dispatch gate fails closed with 449.</p>
 */
public interface DispatchEvidenceVerifier {

    /** Evidence handle prepared in the transaction. Its verifier interprets it; clients do not receive it. */
    interface PreparedEvidence {
    }

    /** Final dispatch contents. The targets are fixed and taskId matches the task that will be persisted. */
    record DispatchContext(String scriptContent, Long userId,
                           List<TaskTargetSnapshot.Target> targets,
                            int timeoutSeconds, String taskId, String scriptType,
                            com.easyshell.server.model.dto.DispatchProvenance provenance) {
        public DispatchContext(String scriptContent, Long userId, List<TaskTargetSnapshot.Target> targets,
                               int timeoutSeconds, String taskId, String scriptType) {
            this(scriptContent, userId, targets, timeoutSeconds, taskId, scriptType,
                    com.easyshell.server.model.dto.DispatchProvenance.global(userId));
        }
        /** Existing workflow producers dispatch shell content. */
        public DispatchContext(String scriptContent, Long userId, List<TaskTargetSnapshot.Target> targets,
                               int timeoutSeconds, String taskId) {
            this(scriptContent, userId, targets, timeoutSeconds, taskId, "shell");
        }
        public DispatchContext {
            targets = List.copyOf(targets);
            if (provenance == null || !java.util.Objects.equals(userId, provenance.actorUserId()))
                throw new IllegalArgumentException("Dispatch provenance required");
        }

        @Override
        public String toString() {
            return "DispatchContext[userId=" + userId + ", targets=" + targets
                    + ", timeoutSeconds=" + timeoutSeconds + ", taskId=" + taskId + "]";
        }
    }

    /** Authority checked by this verifier. */
    DispatchAuthority supports();

    /** Route evidence before taking any locks. Legacy human evidence belongs to workflow. */
    default boolean acceptsEvidence(String evidenceRef) {
        return supports() != DispatchAuthority.HUMAN_APPROVED
                || (evidenceRef != null && evidenceRef.startsWith("workflow_approval:"));
    }

    /** Prepare evidence before locking target identities. Verifiers without an implementation do not support this flow. */
    default PreparedEvidence prepare(String evidenceRef, Long userId) {
        return null;
    }

    /** Verify and consume evidence at the single risk gate in the same transaction that writes the real task. */
    default String verifyAndConsume(PreparedEvidence prepared, String evidenceRef, DispatchContext context) {
        return verify(evidenceRef, context.scriptContent(), context.userId());
    }

    /**
     * Verify the evidence.
     *
     * @param evidenceRef caller-supplied reference, such as an approval task or scheduled task ID
     * @param scriptContent full script after parameter replacement, used for built-in script hash comparisons
     * @param userId user initiating dispatch
     * @return a traceable description for audit if valid, or {@code null} otherwise
     */
    String verify(String evidenceRef, String scriptContent, Long userId);
}
