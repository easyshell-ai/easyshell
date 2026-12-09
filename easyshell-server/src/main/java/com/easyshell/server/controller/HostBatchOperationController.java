package com.easyshell.server.controller;

import com.easyshell.server.common.result.R;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.dto.HostBatchOperation.Preview;
import com.easyshell.server.model.dto.HostBatchOperation.Receipt;
import com.easyshell.server.model.dto.HostBatchOperation.Request;
import com.easyshell.server.security.ActiveUser;
import com.easyshell.server.security.CurrentUser;
import com.easyshell.server.security.JwtAuthenticationFilter;
import com.easyshell.server.security.JwtUtils;
import com.easyshell.server.service.HostBatchService;
import com.easyshell.server.service.HostBatchService.ApprovalSession;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/api/v1/host/batch-operations")
@PreAuthorize("hasRole('USER')")
@RequiredArgsConstructor
public class HostBatchOperationController {
    private final HostBatchService batches;
    private final JwtUtils jwt;

    @PostMapping("/preview")
    public R<Preview> preview(@RequestBody Request request, @CurrentUser ActiveUser actor,
            @RequestAttribute(JwtAuthenticationFilter.ATTR_SESSION_GENERATION) Long generation,
            @RequestHeader("Authorization") String authorization, HttpServletResponse response) {
        noStore(response);
        return R.ok(batches.preview(request, actor, session(generation, authorization)));
    }

    @PostMapping("/{id}/confirm")
    public R<Receipt> confirm(@PathVariable String id, @CurrentUser ActiveUser actor,
            @RequestAttribute(JwtAuthenticationFilter.ATTR_SESSION_GENERATION) Long generation,
            @RequestHeader("Authorization") String authorization, HttpServletResponse response) {
        noStore(response);
        return R.ok(batches.confirm(id, actor, session(generation, authorization)));
    }

    @GetMapping
    public R<List<Receipt>> recent(@CurrentUser ActiveUser actor, @RequestParam(defaultValue = "20") int limit,
            @RequestAttribute(JwtAuthenticationFilter.ATTR_SESSION_GENERATION) Long generation,
            @RequestHeader("Authorization") String authorization,
            HttpServletResponse response) {
        noStore(response);
        return R.ok(batches.recent(actor, session(generation, authorization), Math.max(1, Math.min(limit, 50))));
    }

    @GetMapping("/{id}")
    public R<Receipt> receipt(@PathVariable String id, @CurrentUser ActiveUser actor,
            @RequestAttribute(JwtAuthenticationFilter.ATTR_SESSION_GENERATION) Long generation,
            @RequestHeader("Authorization") String authorization, HttpServletResponse response) {
        noStore(response);
        return R.ok(batches.receipt(id, actor, session(generation, authorization)));
    }

    @PostMapping("/{id}/continue")
    public R<Receipt> expand(@PathVariable String id, @CurrentUser ActiveUser actor,
            @RequestAttribute(JwtAuthenticationFilter.ATTR_SESSION_GENERATION) Long generation,
            @RequestHeader("Authorization") String authorization, HttpServletResponse response) {
        noStore(response);
        return R.ok(batches.expand(id, actor, session(generation, authorization)));
    }

    @PostMapping("/{id}/retry")
    public R<Preview> retry(@PathVariable String id, @CurrentUser ActiveUser actor,
            @RequestAttribute(JwtAuthenticationFilter.ATTR_SESSION_GENERATION) Long generation,
            @RequestHeader("Authorization") String authorization, HttpServletResponse response) {
        noStore(response);
        return R.ok(batches.retry(id, actor, session(generation, authorization)));
    }

    private ApprovalSession session(long generation, String authorization) {
        // The authentication filter already validated this access grant. Its non-secret ID
        // distinguishes separate logins that share the account's revocation generation.
        try {
            if (authorization.startsWith("Bearer ")) {
                var claims = jwt.parseToken(authorization.substring(7));
                String tokenId = claims.getId();
                if (tokenId != null && tokenId.matches("[a-f0-9-]{36}") && claims.getExpiration() != null) {
                    return new ApprovalSession(generation, tokenId, claims.getExpiration().toInstant());
                }
            }
        } catch (io.jsonwebtoken.JwtException invalid) {
            // A grant can expire between filter authentication and controller admission.
        }
        throw new BusinessException(401, "BATCH_APPROVAL_SESSION_REQUIRED", "BATCH_APPROVAL_SESSION_REQUIRED");
    }

    private static void noStore(HttpServletResponse response) {
        response.setHeader("Cache-Control", "no-store");
    }
}
