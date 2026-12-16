package com.easyshell.server.ai.service;

import com.easyshell.server.ai.model.dto.AiChatRequest;
import com.easyshell.server.ai.repository.AiChatSubmissionRepository;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.security.LiteUserAccess;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import java.nio.charset.StandardCharsets;
import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.TreeMap;

/** Persistent at-most-once admission, including new-session submissions whose response was lost. */
@Service
public class AiChatSubmissionService {
    // Outside the SHA-256 digest domain. Older servers see a conflicting request and never start it.
    private static final String ABANDONED_DIGEST = "ABANDONED";
    private static final String RETIRED_DIGEST = "RETIRED";
    private final AiChatSubmissionRepository submissions;
    private final AiChatService chat;
    private final LiteUserAccess users;
    private final ObjectMapper json;

    public AiChatSubmissionService(AiChatSubmissionRepository submissions, AiChatService chat,
                                   LiteUserAccess users, ObjectMapper json) {
        this.submissions = submissions;
        this.chat = chat;
        this.users = users;
        this.json = json;
    }

    public record Result(String status, boolean retryable, String runId, String sessionId, AiChatRuns.Snapshot run,
                         boolean canRetire, boolean sessionUnavailable) {
        public Result(String status, boolean retryable, String runId, String sessionId, AiChatRuns.Snapshot run) {
            this(status, retryable, runId, sessionId, run, false, false);
        }
    }

    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public Result submit(AiChatRequest request, Long userId, String key, String sourceIp) {
        return submit(request, userId, key, sourceIp, (runId, sessionId) -> {});
    }

    /** Internal callers can bind a newly registered run before its source is subscribed. */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public Result submit(AiChatRequest request, Long userId, String key, String sourceIp,
                         java.util.function.BiConsumer<String, String> bindBeforeExecution) {
        users.requireActive(userId);
        String keyDigest = keyDigest(key);
        if (request == null) throw new BusinessException(400, "Chat request is required");
        byte[] canonical;
        AiChatRequest frozen;
        try {
            // Sort all property names, retaining list order; snapshot before hashing and startup.
            canonical = json.writeValueAsBytes(json.convertValue(request, new TypeReference<TreeMap<String, Object>>() {}));
            frozen = json.readValue(canonical, AiChatRequest.class);
            frozen.setInteractiveChat(request.isInteractiveChat());
            frozen.setQueuedChat(request.isQueuedChat());
        } catch (IOException | IllegalArgumentException invalid) {
            throw new BusinessException(400, "Invalid chat request");
        }
        String requestDigest = digest(canonical);
        if (!submissions.claim(userId, keyDigest, requestDigest)) {
            var existing = submissions.find(userId, keyDigest)
                    .orElseThrow(() -> new BusinessException(409, "Chat submission unavailable; query its status"));
            if (ABANDONED_DIGEST.equals(existing.requestDigest())) return abandoned();
            if (RETIRED_DIGEST.equals(existing.requestDigest())) return retired();
            if (!requestDigest.equals(existing.requestDigest())) {
                throw new BusinessException(409, "Idempotency request conflict");
            }
            return result(existing, userId);
        }
        // Claim already committed. Startup and model scheduling never hold the store transaction.
        try {
            var run = chat.startRun(frozen, userId, sourceIp,
                    (runId, sessionId) -> {
                        if (frozen.getAutoApprove() == null) {
                            submissions.associate(userId, keyDigest, requestDigest, runId, sessionId);
                        } else {
                            submissions.associate(userId, keyDigest, requestDigest, runId, sessionId,
                                    () -> chat.initializeApproval(userId, sessionId, frozen.getAutoApprove()));
                        }
                        bindBeforeExecution.accept(runId, sessionId);
                    });
            return new Result("ASSOCIATED", false, run.runId(), run.sessionId(), run);
        } catch (com.easyshell.server.ai.security.ChatAdmissionRejection rejected) {
            try {
                // Only an unexpired claim may be released, even for side-effect-free rejection.
                if (!submissions.release(userId, keyDigest, requestDigest)) return currentOutcome(userId, keyDigest);
            } catch (RuntimeException unavailable) {
                return currentOutcome(userId, keyDigest);
            }
            throw rejected;
        } catch (RuntimeException uncertain) {
            return currentOutcome(userId, keyDigest);
        }
    }

    private Result currentOutcome(Long userId, String keyDigest) {
        // A committed binding survives a lost acknowledgement or a failure scheduling the source.
        // If durable facts are temporarily inaccessible, leave the claim alone for a later lookup.
        try {
            return submissions.find(userId, keyDigest).map(entry -> result(entry, userId)).orElseGet(() -> unknown(false));
        } catch (RuntimeException unavailable) {
            return unknown(false);
        }
    }

    public Result lookup(Long userId, String key) {
        users.requireActive(userId);
        return result(submissions.find(userId, keyDigest(key))
                .orElseThrow(() -> new BusinessException(404, "Chat submission not found")), userId);
    }

    /** Fence an unused key without modifying an accepted or in-flight claim. */
    public Result abandon(Long userId, String key) {
        users.requireActive(userId);
        String keyDigest = keyDigest(key);
        if (submissions.claim(userId, keyDigest, ABANDONED_DIGEST)) return abandoned();
        return result(submissions.find(userId, keyDigest)
                .orElseThrow(() -> new BusinessException(409, "Chat submission unavailable; query its status")), userId);
    }

    /** Explicitly leave an expired unknown outcome. This does not assert that a legacy run never started. */
    public Result retire(Long userId, String key) {
        users.requireActive(userId);
        String keyDigest = keyDigest(key);
        var entry = submissions.find(userId, keyDigest)
                .orElseThrow(() -> new BusinessException(404, "Chat submission not found"));
        if ("UNKNOWN".equals(entry.state()) && entry.expired()
                && !ABANDONED_DIGEST.equals(entry.requestDigest()) && !RETIRED_DIGEST.equals(entry.requestDigest())) {
            submissions.retire(userId, keyDigest, entry.requestDigest(), RETIRED_DIGEST);
            return lookup(userId, key);
        }
        return result(entry, userId);
    }

    private Result result(AiChatSubmissionRepository.Entry entry, Long userId) {
        if (ABANDONED_DIGEST.equals(entry.requestDigest())) return abandoned();
        if (RETIRED_DIGEST.equals(entry.requestDigest())) return retired();
        if (!"ASSOCIATED".equals(entry.state())) return unknown(entry.expired());
        AiChatRuns.Snapshot snapshot;
        try {
            snapshot = chat.submittedRunSnapshot(entry.runId(), entry.sessionId(), userId);
        } catch (BusinessException unavailable) {
            if (unavailable.getCode() == 404) {
                // The ledger still proves acceptance, but there is no conversation to open.
                return new Result("ASSOCIATED", false, entry.runId(), entry.sessionId(), null, false, true);
            }
            if (unavailable.getCode() != 410) throw unavailable;
            // The original user's ledger still proves acceptance after the run projection is gone.
            snapshot = new AiChatRuns.Snapshot(entry.runId(), entry.sessionId(), "INTERRUPTED", 1, 0,
                    "", false, List.of(), "PERSISTENT");
        }
        return new Result("ASSOCIATED", false, entry.runId(), entry.sessionId(), snapshot);
    }

    private static Result unknown(boolean canRetire) { return new Result("UNKNOWN", false, null, null, null, canRetire, false); }
    private static Result abandoned() { return new Result("ABANDONED", false, null, null, null); }
    private static Result retired() { return new Result("RETIRED", false, null, null, null); }

    private static String keyDigest(String key) {
        if (key == null || !key.matches("[A-Za-z0-9._:-]{16,128}")) {
            throw new BusinessException(400, "A valid Idempotency-Key header is required (16-128 ASCII token characters)");
        }
        return digest(key.getBytes(StandardCharsets.UTF_8));
    }

    private static String digest(byte[] value) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value)); }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException("SHA-256 unavailable"); }
    }
}
