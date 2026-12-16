package com.easyshell.server.ai.catalog;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.common.result.R;
import com.easyshell.server.security.ActiveUser;
import com.easyshell.server.security.CurrentUser;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@PreAuthorize("hasRole('USER')")
@RequiredArgsConstructor
public class CapabilityController {
    private final CapabilityCatalog catalog;

    @GetMapping("/api/v1/ai/capabilities")
    public ResponseEntity<R<CapabilityCatalog.Preview>> preview(
            @RequestParam(required = false) String sessionId, @CurrentUser ActiveUser actor, HttpServletRequest request) {
        if (sessionId != null && (sessionId.isBlank() || sessionId.length() > 64)) {
            throw new BusinessException(400, "Invalid session ID");
        }
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(R.ok(catalog.preview(actor.id(), request.getRemoteAddr(), sessionId)));
    }
}
