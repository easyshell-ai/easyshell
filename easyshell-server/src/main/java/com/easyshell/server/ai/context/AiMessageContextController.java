package com.easyshell.server.ai.context;

import com.easyshell.server.common.result.R;
import com.easyshell.server.security.LiteUserAccess;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

import static com.easyshell.server.ai.context.AiMessageContextRequests.*;

@RestController
@RequestMapping("/api/v1/ai/chat/context/{sessionId}")
public class AiMessageContextController {
    private final AiMessageContextService context;
    private final LiteUserAccess users;
    public AiMessageContextController(AiMessageContextService context, LiteUserAccess users) {
        this.context = context; this.users = users;
    }

    @GetMapping
    public R<AiMessageContextService.ContextView> read(@PathVariable("sessionId") String sessionId,
            @RequestParam(name = "assistantId", required = false) Long assistantId, Authentication authentication) {
        return R.ok(context.read(sessionId, actor(authentication), assistantId));
    }

    @PostMapping("/revert")
    public R<AiMessageContextService.ContextView> revert(@PathVariable("sessionId") String sessionId,
            @RequestBody RevertRequest request, Authentication authentication, HttpServletRequest http) {
        return R.ok(context.revert(sessionId, request, actor(authentication), http.getRemoteAddr()));
    }

    @PostMapping("/restore")
    public R<AiMessageContextService.ContextView> restore(@PathVariable("sessionId") String sessionId,
            @RequestBody RevisionRequest request, Authentication authentication, HttpServletRequest http) {
        return R.ok(context.restore(sessionId, request, actor(authentication), http.getRemoteAddr()));
    }

    @PostMapping("/commit")
    public R<AiMessageContextService.ContextView> commit(@PathVariable("sessionId") String sessionId,
            @RequestBody RevisionRequest request, Authentication authentication, HttpServletRequest http) {
        return R.ok(context.commit(sessionId, request, actor(authentication), http.getRemoteAddr()));
    }

    @PostMapping("/fork")
    public R<AiMessageContextService.ForkView> fork(@PathVariable("sessionId") String sessionId,
            @RequestBody ForkRequest request,
            @RequestHeader(value = "Idempotency-Key", required = false) String key,
            Authentication authentication, HttpServletRequest http) {
        return R.ok(context.fork(sessionId, request, key, actor(authentication), http.getRemoteAddr()));
    }

    private Long actor(Authentication authentication) {
        return users.requireActive(authentication).getId();
    }

    @ExceptionHandler(org.springframework.http.converter.HttpMessageNotReadableException.class)
    public org.springframework.http.ResponseEntity<R<Void>> malformedBody() {
        return org.springframework.http.ResponseEntity.badRequest().body(R.fail(400, "Invalid chat context request"));
    }
}
