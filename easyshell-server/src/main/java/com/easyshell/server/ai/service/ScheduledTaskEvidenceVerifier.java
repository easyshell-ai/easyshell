package com.easyshell.server.ai.service;

import com.easyshell.server.ai.repository.AiScheduledTaskRepository;
import com.easyshell.server.service.DispatchAuthority;
import com.easyshell.server.service.DispatchEvidenceVerifier;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/**
 * Evidence verifier for {@link DispatchAuthority#USER_SCHEDULED_TASK}.
 *
 * <p>The task ID and owner do not prove that the final script and targets match the
 * configuration the user authorized. Reject scheduled-task evidence until exact
 * binding and concurrency boundaries are in place. LOW risk still follows the
 * single dispatch gate's rules.</p>
 */
@Service
@RequiredArgsConstructor
public class ScheduledTaskEvidenceVerifier implements DispatchEvidenceVerifier {

    private final AiScheduledTaskRepository scheduledTaskRepository;

    @Override
    public DispatchAuthority supports() {
        return DispatchAuthority.USER_SCHEDULED_TASK;
    }

    @Override
    public String verify(String evidenceRef, String scriptContent, Long userId) {
        return null;
    }
}
