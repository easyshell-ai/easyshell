package com.easyshell.server.ai.service;

import com.easyshell.server.ai.model.dto.AiChatRequest;
import com.easyshell.server.ai.model.vo.AiChatQueueItemVO;
import com.easyshell.server.ai.security.ChatAdmissionRejection;
import com.easyshell.server.common.exception.BusinessException;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.util.function.BiFunction;
import java.util.function.Function;

/** The caller has locked and authorized the session. Receipt and queue insert share its transaction. */
final class AiChatQueueAdmission {
    static final int MAX_REQUEST_BYTES = 256 * 1024;

    private AiChatQueueAdmission() {}

    /** A pending human offer cannot authorize a different owner, transcript or delegated child. */
    static void requireRoot(AiChatQueueRepository.DeliverySession session, String sessionId, long actor) {
        if (!sessionId.equals(session.id())) throw new ChatAdmissionRejection(409, "SESSION_BINDING_CONFLICT");
        if (actor != session.owner()) throw new ChatAdmissionRejection(403, "无权操作该会话");
        if (session.generation()) throw new ChatAdmissionRejection(409, "FINDING_GENERATION_PROTECTED");
        if (session.parentId() != null) throw new ChatAdmissionRejection(400, "子 Agent 会话只读，不能排队发送");
        if (session.archived()) throw new ChatAdmissionRejection(409, "Legacy session operation unavailable");
    }

    /** Apply the same serialized size limit to initial offers and edits, including attachment metadata. */
    static String encode(ObjectMapper json, AiChatRequest request) {
        String encoded;
        try {
            encoded = json.writeValueAsString(request);
        } catch (com.fasterxml.jackson.core.JsonProcessingException invalid) {
            throw new BusinessException(400, "无法保存排队消息");
        }
        if (encoded.getBytes(StandardCharsets.UTF_8).length > MAX_REQUEST_BYTES) {
            throw new BusinessException(400, "排队消息过大");
        }
        return encoded;
    }

    static AiChatQueueItemVO admit(AiChatQueueRepository queue, ObjectMapper json, String route,
                                   String sessionId, long actor, AiChatRequest request,
                                   Function<AiChatRequest, AiChatQueueItemVO> insert) {
        return admit(queue, json, route, sessionId, actor, request, (input, ignored) -> insert.apply(input));
    }

    static AiChatQueueItemVO admit(AiChatQueueRepository queue, ObjectMapper json, String route,
                                   String sessionId, long actor, AiChatRequest request,
                                   BiFunction<AiChatRequest, String, AiChatQueueItemVO> insert) {
        if (request.getConnectorQueryIds() != null) {
            throw BusinessException.coded(400, "EXTERNAL_DIRECT_TURN_REQUIRED");
        }
        if (request.getCancelQuestion() != null) {
            throw new BusinessException(400, "Question decisions cannot be queued");
        }
        if (request.getExpectedRunId() != null
                && (!AiChatQueueRepository.DELIVERY_STEER.equals(route) || request.getDeliveryKey() == null)) {
            throw new BusinessException(400, "expectedRunId requires a steer with a deliveryKey");
        }
        if (request.getDeliveryKey() == null) return insert.apply(request, null);
        if (request.getSessionId() != null && !sessionId.equals(request.getSessionId())) throw conflict();

        // Freeze the original run expectation too. Only a new admission may compare it to the live run.
        var snapshot = AiChatSubmissionService.freeze(json, request);
        var frozen = snapshot.request();
        String key = digest(frozen.getDeliveryKey());
        String payload = digest(route + ":" + snapshot.digest());
        long generation = queue.deliveryGeneration(actor);
        if (!Long.valueOf(generation).equals(request.getDeliveryGeneration())) {
            throw new BusinessException(401, "User session is no longer valid");
        }

        var prior = queue.receipt(key);
        if (prior.isPresent()) {
            var receipt = prior.get();
            if (receipt.actor() != actor || receipt.generation() != generation
                    || !sessionId.equals(receipt.sessionId()) || !payload.equals(receipt.payload())) {
                throw conflict();
            }
            // Replay the original admission, even after edits, delivery, deletion or a run transition.
            return new AiChatQueueItemVO(receipt.itemId(), sessionId, frozen.getMessage(), "PENDING",
                    receipt.delivery(), 0, null, receipt.createdAt().toString());
        }
        String expectedRunId = frozen.getExpectedRunId();
        frozen.setDeliveryKey(null);
        var accepted = insert.apply(frozen, expectedRunId);
        queue.recordReceipt(key, actor, generation, payload, accepted);
        return accepted;
    }

    private static String digest(String value) {
        return AiChatSubmissionService.digest(value.getBytes(StandardCharsets.UTF_8));
    }

    static BusinessException conflict() {
        return new BusinessException(409, "Chat delivery request conflict");
    }
}
