package com.easyshell.server.ai.service;

import com.easyshell.server.ai.model.dto.AiChatRequest;
import com.easyshell.server.ai.repository.AiChatSubmissionRepository;
import com.easyshell.server.ai.repository.AiChatSubmissionRepository.QueueFence;
import com.easyshell.server.ai.security.ChatAdmissionRejection;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.hostsecurity.model.FindingScriptRef;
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
import java.util.Locale;
import java.util.Objects;
import java.util.TreeMap;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** Persistent at-most-once admission, including new-session submissions whose response was lost. */
@Service
public class AiChatSubmissionService {
    // Outside the SHA-256 digest domain. Older servers see a conflicting request and never start it.
    private static final String ABANDONED_DIGEST = "ABANDONED";
    private static final String RETIRED_DIGEST = "RETIRED";
    private static final String QUEUE_PREFIX = "chat-queue-";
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

    public record ReviewFork(String fromSessionId, String sessionId, String runId, String incidentRef) {}

    public record Result(String status, boolean retryable, String runId, String sessionId, AiChatRuns.Snapshot run,
                         boolean canRetire, boolean sessionUnavailable, ReviewFork reviewFork) {
        public Result(String status, boolean retryable, String runId, String sessionId, AiChatRuns.Snapshot run) {
            this(status, retryable, runId, sessionId, run, false, false, null);
        }
    }

    record Frozen(AiChatRequest request, String digest) {}

    static String queueKey(long id) {
        return QUEUE_PREFIX + String.format(Locale.ROOT, "%019d", id);
    }

    static String queueKeyDigest(long id) {
        return digest(queueKey(id).getBytes(StandardCharsets.UTF_8));
    }

    /** Only a dispatcher with a live durable claim can use the reserved key space. */
    record QueueBinding(AiChatQueueRepository.Claim claim, SubagentTerminalNotificationService.Notification report,
                        AiChatQueueRepository queue, Consumer<AiChatService.ReportDeferred> deferReport)
            implements BiConsumer<String, String> {
        QueueFence fence(String key, long actor, Frozen input) {
            var row = claim.row();
            if (!queueKey(row.id()).equals(key) || row.userId() != actor
                    || !row.sessionId().equals(input.request().getSessionId()) || input.request().getAutoApprove() != null) {
                throw new BusinessException(409, "Invalid queue submission");
            }
            if (report != null && (!Objects.equals(report.queueItemId(), row.id()) || report.userId() != actor
                    || !row.sessionId().equals(report.parentSessionId())
                    || !Boolean.FALSE.equals(input.request().getEnableTools()))) {
                throw new BusinessException(409, "Invalid report submission");
            }
            return new QueueFence(claim.binding(input.digest(), reportContext()), this::requireDelivery);
        }

        private String reportContext() {
            return report == null ? null : SubagentTerminalNotificationService.renderSyntheticMessage(report);
        }

        private void requireDelivery() {
            var session = queue.requireOwner(claim, reportContext());
            if (report == null) {
                queue.requireUserDelivery(claim.row().sessionId());
                AiChatQueueAdmission.requireRoot(session, claim.row().sessionId(), claim.row().userId());
            }
        }

        QueueFence releaseFence(String binding, ChatAdmissionRejection rejection) {
            // A revoked sender may still relinquish its exact unassociated reservation.
            Runnable lockOwner = () -> queue.requireOwner(claim, reportContext());
            if (report != null && rejection instanceof AiChatService.ReportDeferred busy) {
                return new QueueFence(binding, lockOwner, () -> deferReport.accept(busy));
            }
            return new QueueFence(binding, lockOwner);
        }

        @Override public void accept(String runId, String sessionId) {
            if (!claim.row().sessionId().equals(sessionId) || runId == null || runId.isBlank()) {
                throw new IllegalStateException("Unexpected queue run binding");
            }
            requireDelivery();
        }
    }

    static Frozen freeze(ObjectMapper json, AiChatRequest request) {
        try {
            // Preserve the existing submission digest, including list order and omitted optional fields.
            byte[] canonical = json.writeValueAsBytes(json.convertValue(request, new TypeReference<TreeMap<String, Object>>() {}));
            var frozen = json.readValue(canonical, AiChatRequest.class);
            frozen.setInteractiveChat(request.isInteractiveChat());
            frozen.setQueuedChat(request.isQueuedChat());
            frozen.setRelayChat(request.isRelayChat());
            return new Frozen(frozen, digest(canonical));
        } catch (IOException | IllegalArgumentException invalid) {
            throw new BusinessException(400, "Invalid chat request");
        }
    }

    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public Result submit(AiChatRequest request, Long userId, String key, String sourceIp) {
        return submit(request, userId, key, sourceIp, (runId, sessionId) -> {});
    }

    /** Internal callers can bind a newly registered run before its source is subscribed. */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public Result submit(AiChatRequest request, Long userId, String key, String sourceIp,
                         BiConsumer<String, String> bindBeforeExecution) {
        return submit(request, userId, key, sourceIp, bindBeforeExecution, null);
    }

    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public Result submitInvestigation(AiChatRequest request, ChatLaunch.Investigation start, String key,
                                      String sourceIp, BiConsumer<String, String> bindBeforeExecution) {
        if (start.schedule() != null || !start.sessionId().equals(request.getSessionId())
                || bindBeforeExecution instanceof QueueBinding) {
            throw new BusinessException(409, "SCAN_RUN_BINDING_CONFLICT");
        }
        return submit(request, start.actorId(), key, sourceIp, Objects.requireNonNull(bindBeforeExecution), start);
    }

    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public Result submitGeneration(FindingScriptRef ref, String key, String sourceIp) {
        long actor = ref.actorId();
        users.requireActive(actor);
        String keyDigest = generationKeyDigest(key);
        // A versioned tuple keeps opaque agent IDs unambiguous and independent of chat DTO defaults.
        String requestDigest = digest(json.createArrayNode().add("finding-generation/v1").add(ref.findingId())
                .add(ref.agentId()).add(ref.generation()).add(ref.kind().name()).add(actor)
                .toString().getBytes(StandardCharsets.UTF_8));
        return admit(actor, keyDigest, requestDigest, null, null, () -> {
            var run = chat.startGenerationRun(new ChatLaunch.Generation(ref), sourceIp,
                    (runId, sessionId) -> submissions.associate(actor, keyDigest, requestDigest, runId, sessionId));
            return associated(run);
        });
    }

    public Result lookupGeneration(Long actor, String key) {
        users.requireActive(actor);
        return lookupDigest(actor, generationKeyDigest(key));
    }

    private Result submit(AiChatRequest request, Long userId, String key, String sourceIp,
                          BiConsumer<String, String> bindBeforeExecution, ChatLaunch.Investigation investigation) {
        users.requireActive(userId);
        QueueBinding queue = bindBeforeExecution instanceof QueueBinding binding ? binding : null;
        String keyDigest = queue == null ? keyDigest(key) : queueKeyDigest(queue.claim().row().id());
        if (request == null) throw new BusinessException(400, "Chat request is required");
        var snapshot = freeze(json, request);
        AiChatRequest frozen = snapshot.request();
        if (frozen.getConnectorQueryIds() != null && (frozen.getConnectorId() == null || frozen.isQueuedChat()
                || queue != null || investigation != null)) {
            throw BusinessException.coded(400, "EXTERNAL_INVALID_QUERY");
        }
        String requestDigest = snapshot.digest();
        QueueFence fence = queue == null ? null : queue.fence(key, userId, snapshot);
        return admit(userId, keyDigest, requestDigest, queue, fence, () -> {
            AiChatService.SubmissionBinding associate = (runId, sessionId, origin) -> {
                if (origin != null) {
                    if (queue != null || investigation != null || !frozen.isInteractiveChat() || frozen.isQueuedChat()
                            || !origin.sessionId().equals(frozen.getSessionId()) || origin.sessionId().equals(sessionId)
                            || frozen.getAutoApprove() != null) throw bindingConflict();
                    submissions.associateReview(userId, keyDigest, requestDigest, runId, sessionId,
                            origin.sessionId(), origin.incidentRef());
                    bindBeforeExecution.accept(runId, sessionId);
                    return;
                }
                if (changesSession(frozen, sessionId)) throw bindingConflict();
                if (queue != null) {
                    var admission = new QueueFence(fence.binding(), () -> bindBeforeExecution.accept(runId, sessionId));
                    submissions.associate(userId, keyDigest, requestDigest, runId, sessionId, () -> {}, admission);
                    return;
                }
                if (frozen.getAutoApprove() == null) {
                    submissions.associate(userId, keyDigest, requestDigest, runId, sessionId);
                } else {
                    submissions.associate(userId, keyDigest, requestDigest, runId, sessionId,
                            () -> chat.initializeApproval(userId, sessionId, frozen.getAutoApprove()));
                }
                bindBeforeExecution.accept(runId, sessionId);
            };
            AiChatRuns.Snapshot run;
            if (investigation != null) run = chat.startInvestigationRun(frozen, investigation, sourceIp, associate);
            else if (queue != null && queue.report() != null) {
                run = chat.startReport(frozen, userId, sourceIp, associate, queue.report());
            } else if (queue != null) {
                run = chat.startQueuedRun(frozen, userId, sourceIp, associate, queue.claim().row().id());
            } else run = chat.startRun(frozen, userId, sourceIp, associate);
            if (changesSession(frozen, run.sessionId())) return currentOutcome(userId, keyDigest);
            return associated(run);
        });
    }

    private static Result associated(AiChatRuns.Snapshot run) {
        return new Result("ASSOCIATED", false, run.runId(), run.sessionId(), run);
    }

    private Result admit(Long userId, String keyDigest, String requestDigest, QueueBinding queue,
                         QueueFence fence, Supplier<Result> start) {
        if (!submissions.claim(userId, keyDigest, requestDigest, fence)) {
            // Never accept a pre-upgrade public collision as a dispatcher receipt. The owner
            // reconciles the exact queue binding under the session lock, including lost replies.
            if (queue != null) return unknown(false);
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
            return start.get();
        } catch (ChatAdmissionRejection rejected) {
            try {
                // Only an unexpired claim may be released, even for side-effect-free rejection.
                QueueFence release = queue == null ? null : queue.releaseFence(fence.binding(), rejected);
                if (!submissions.release(userId, keyDigest, requestDigest, release)) {
                    return queue == null ? currentOutcome(userId, keyDigest) : unknown(false);
                }
            } catch (RuntimeException unavailable) {
                return queue == null ? currentOutcome(userId, keyDigest) : unknown(false);
            }
            throw rejected;
        } catch (RuntimeException uncertain) {
            return queue == null ? currentOutcome(userId, keyDigest) : unknown(false);
        }
    }

    private static ChatAdmissionRejection bindingConflict() {
        return new ChatAdmissionRejection(409, "SESSION_BINDING_CONFLICT");
    }

    private static boolean changesSession(AiChatRequest request, String assigned) {
        String requested = request.getSessionId();
        return requested != null && !requested.isBlank() && !requested.equals(assigned);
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
        return lookupDigest(userId, keyDigest(key));
    }

    private Result lookupDigest(Long userId, String digest) {
        return result(submissions.find(userId, digest)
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
        var fork = entry.reviewFromSessionId() == null ? null
                : new ReviewFork(entry.reviewFromSessionId(), entry.sessionId(), entry.runId(), entry.reviewIncidentRef());
        AiChatRuns.Snapshot snapshot;
        try {
            snapshot = chat.submittedRunSnapshot(entry.runId(), entry.sessionId(), userId);
        } catch (BusinessException unavailable) {
            if (unavailable.getCode() == 404) {
                // The ledger still proves acceptance, but there is no conversation to open.
                return new Result("ASSOCIATED", false, entry.runId(), entry.sessionId(), null, false, true, fork);
            }
            if (unavailable.getCode() != 410) throw unavailable;
            // The original user's ledger still proves acceptance after the run projection is gone.
            snapshot = new AiChatRuns.Snapshot(entry.runId(), entry.sessionId(), "INTERRUPTED", 1, 0,
                    "", false, List.of(), "PERSISTENT");
        }
        return new Result("ASSOCIATED", false, entry.runId(), entry.sessionId(), snapshot, false, false, fork);
    }

    private static Result unknown(boolean canRetire) { return new Result("UNKNOWN", false, null, null, null, canRetire, false, null); }
    private static Result abandoned() { return new Result("ABANDONED", false, null, null, null); }
    private static Result retired() { return new Result("RETIRED", false, null, null, null); }

    private static String keyDigest(String key) {
        return digest(validKey(key).getBytes(StandardCharsets.UTF_8));
    }

    private static String generationKeyDigest(String key) {
        // NUL is outside the ordinary and queue key alphabets.
        return digest(("finding-generation/v1\0" + validKey(key)).getBytes(StandardCharsets.UTF_8));
    }

    private static String validKey(String key) {
        if (key == null || key.startsWith(QUEUE_PREFIX) || !key.matches("[A-Za-z0-9._:-]{16,128}")) {
            throw new BusinessException(400, "A valid Idempotency-Key header is required (16-128 ASCII token characters)");
        }
        return key;
    }

    static String digest(byte[] value) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value)); }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException("SHA-256 unavailable"); }
    }
}
