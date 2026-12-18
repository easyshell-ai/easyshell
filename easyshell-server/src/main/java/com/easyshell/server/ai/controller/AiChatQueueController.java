package com.easyshell.server.ai.controller;

import com.easyshell.server.ai.model.dto.AiChatRequest;
import com.easyshell.server.ai.model.vo.AiChatQueueItemVO;
import com.easyshell.server.ai.model.vo.AiChatQueueSendNowResult;
import com.easyshell.server.ai.service.AiChatQueueService;
import com.easyshell.server.common.result.R;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/** Persistent follow-up queue shared by refreshes, tabs and devices. */
@RestController
@RequestMapping("/api/v1/ai/chat/queue")
@RequiredArgsConstructor
@PreAuthorize("hasRole('USER')")
public class AiChatQueueController {
    private final AiChatQueueService queue;

    @GetMapping
    public R<List<AiChatQueueItemVO>> list(@RequestParam(required = false) String sessionId, Authentication auth) {
        return R.ok(queue.list(userId(auth), sessionId));
    }

    @PostMapping
    public R<AiChatQueueItemVO> enqueue(@RequestBody AiChatRequest request, Authentication auth,
                                        HttpServletRequest httpRequest) {
        request.setDeliveryGeneration((Long) httpRequest.getAttribute(
                com.easyshell.server.security.JwtAuthenticationFilter.ATTR_SESSION_GENERATION));
        return R.ok(queue.enqueue(request, userId(auth), httpRequest.getRemoteAddr()));
    }

    @PatchMapping("/{id}")
    public R<AiChatQueueItemVO> edit(@PathVariable long id, @RequestBody Map<String, String> body, Authentication auth) {
        return R.ok(queue.edit(id, userId(auth), body.get("message")));
    }

    @DeleteMapping("/{id}")
    public R<Void> remove(@PathVariable long id, Authentication auth) {
        queue.remove(id, userId(auth));
        return R.ok();
    }

    /** @deprecated clients use {@code /send-now}; retained for a rolling deploy. */
    @Deprecated
    @PostMapping("/{id}/take")
    public R<AiChatRequest> take(@PathVariable long id, Authentication auth) {
        return R.ok(queue.take(id, userId(auth)));
    }

    /** @deprecated clients use {@code /send-now}; retained for a rolling deploy. */
    @Deprecated
    @PostMapping("/{id}/dispatch")
    public R<Void> dispatch(@PathVariable long id, Authentication auth) {
        queue.dispatchNow(id, userId(auth));
        return R.ok();
    }

    /**
     * One server-side send-now request. 200 means a steer was accepted or a run was
     * started; 202 means the row stays queued until the current answer ends.
     */
    @PostMapping("/{id}/send-now")
    public ResponseEntity<R<AiChatQueueSendNowResult>> sendNow(@PathVariable long id, Authentication auth,
            @RequestBody(required = false) AiChatRequest.CancelQuestion cancelQuestion) {
        AiChatQueueSendNowResult result = cancelQuestion == null ? queue.sendNow(id, userId(auth))
                : queue.sendNow(id, userId(auth), cancelQuestion);
        int status = switch (result.action()) {
            case AiChatQueueSendNowResult.STEER, AiChatQueueSendNowResult.DISPATCHED -> 200;
            case AiChatQueueSendNowResult.QUEUED, AiChatQueueSendNowResult.QUEUED_AFTER_RUN -> 202;
            default -> 409;
        };
        String message = result.reason() == null ? "success" : result.reason();
        R<AiChatQueueSendNowResult> body = status == 200
                ? R.ok(result) : R.of(status, message, result);
        return ResponseEntity.status(status).body(body);
    }

    /** @deprecated clients use {@code /send-now}; retained for a rolling deploy. */
    @Deprecated
    @PostMapping("/{id}/complete")
    public R<Void> complete(@PathVariable long id, Authentication auth) {
        queue.complete(id, userId(auth));
        return R.ok();
    }

    /** @deprecated clients use {@code /send-now}; retained for a rolling deploy. */
    @Deprecated
    @PostMapping("/{id}/release")
    public R<Void> release(@PathVariable long id, Authentication auth) {
        queue.release(id, userId(auth));
        return R.ok();
    }

    @PostMapping("/{id}/retry")
    public R<Void> retry(@PathVariable long id, Authentication auth) {
        queue.retry(id, userId(auth));
        return R.ok();
    }

    private Long userId(Authentication auth) {
        return (Long) auth.getPrincipal();
    }
}
