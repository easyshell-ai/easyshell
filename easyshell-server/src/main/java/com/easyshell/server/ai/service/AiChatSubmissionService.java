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
import java.util.TreeMap;

/** Persistent at-most-once admission, including new-session submissions whose response was lost. */
@Service
public class AiChatSubmissionService {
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

    public record Result(String status, boolean retryable, String runId, String sessionId, AiChatRuns.Snapshot run) {}

    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public Result submit(AiChatRequest request, Long userId, String key, String sourceIp) {
        users.requireActive(userId);
        String keyDigest = keyDigest(key);
        if (request == null) throw new BusinessException(400, "Chat request is required");
        byte[] canonical;
        AiChatRequest frozen;
        try {
            // Sort all property names, retaining list order; snapshot before hashing and startup.
            canonical = json.writeValueAsBytes(json.convertValue(request, new TypeReference<TreeMap<String, Object>>() {}));
            frozen = json.readValue(canonical, AiChatRequest.class);
        } catch (IOException | IllegalArgumentException invalid) {
            throw new BusinessException(400, "Invalid chat request");
        }
        String requestDigest = digest(canonical);
        if (!submissions.claim(userId, keyDigest, requestDigest)) {
            var existing = submissions.find(userId, keyDigest)
                    .orElseThrow(() -> new BusinessException(409, "Chat submission unavailable; query its status"));
            if (!requestDigest.equals(existing.requestDigest())) {
                throw new BusinessException(409, "Idempotency request conflict");
            }
            return result(existing, userId);
        }
        // Claim already committed. Startup and model scheduling never hold the store transaction.
        try {
            var run = chat.startRun(frozen, userId, sourceIp);
            submissions.associate(userId, keyDigest, requestDigest, run.runId(), run.sessionId());
            return new Result("ASSOCIATED", false, run.runId(), run.sessionId(), run);
        } catch (com.easyshell.server.ai.security.ChatAdmissionRejection rejected) {
            // Deterministic, side-effect-free admission rejection: release the claim so the
            // caller sees the real error instead of an ambiguous UNKNOWN that looks retryable.
            submissions.release(userId, keyDigest, requestDigest);
            throw rejected;
        } catch (RuntimeException uncertain) {
            // Startup or association commit may already have taken effect. Never release or redispatch.
            return unknown();
        }
    }

    public Result lookup(Long userId, String key) {
        users.requireActive(userId);
        return result(submissions.find(userId, keyDigest(key))
                .orElseThrow(() -> new BusinessException(404, "Chat submission not found")), userId);
    }

    private Result result(AiChatSubmissionRepository.Entry entry, Long userId) {
        if (!"ASSOCIATED".equals(entry.state())) return unknown();
        return new Result("ASSOCIATED", false, entry.runId(), entry.sessionId(), chat.runSnapshot(entry.runId(), userId));
    }

    private static Result unknown() { return new Result("UNKNOWN", false, null, null, null); }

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
