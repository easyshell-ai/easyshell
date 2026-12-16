package com.easyshell.server.ai.action;

import com.easyshell.server.common.result.R;
import com.easyshell.server.security.ActiveUser;
import com.easyshell.server.security.CurrentUser;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.http.MediaType;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

@RestController
@RequestMapping("/api/v1/ai/chat/drafts")
@PreAuthorize("hasRole('USER')")
@RequiredArgsConstructor
public class BusinessDraftController {
    private static final int MAX_BODY_BYTES = 128 * 1024;
    private final BusinessDrafts drafts;

    @GetMapping("/{id}")
    public R<BusinessDraft> get(@PathVariable String id, @CurrentUser ActiveUser actor) {
        return R.ok(drafts.get(actor.id(), id));
    }

    @PutMapping(value = "/{id}", consumes = MediaType.APPLICATION_JSON_VALUE)
    public R<BusinessDraft> edit(@PathVariable String id, HttpServletRequest request, @CurrentUser ActiveUser actor) {
        // Preserve duplicate keys for the strict draft decoder, and finish reading before locking the draft.
        try {
            byte[] bytes = request.getInputStream().readNBytes(MAX_BODY_BYTES + 1);
            if (bytes.length > MAX_BODY_BYTES) throw DraftInputs.invalid();
            String body = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
            return R.ok(drafts.edit(actor.id(), id, body));
        } catch (IOException invalid) {
            throw DraftInputs.invalid();
        }
    }
}
