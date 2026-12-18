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
import org.springframework.web.bind.annotation.PostMapping;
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

    @GetMapping("/{id}/reply")
    public R<BusinessDrafts.Reply> reply(@PathVariable String id, @CurrentUser ActiveUser actor) {
        return R.ok(drafts.reply(actor.id(), id));
    }

    @PutMapping(value = "/{id}", consumes = MediaType.APPLICATION_JSON_VALUE)
    public R<BusinessDraft> edit(@PathVariable String id, HttpServletRequest request, @CurrentUser ActiveUser actor) {
        return R.ok(drafts.edit(actor.id(), id, read(request)));
    }

    private record Cancel(long version) {}

    @PostMapping(value = "/{id}/cancel", consumes = MediaType.APPLICATION_JSON_VALUE)
    public R<BusinessDraft> cancel(@PathVariable String id, HttpServletRequest request, @CurrentUser ActiveUser actor) {
        var decision = DraftInputs.decode(read(request), Cancel.class);
        if (decision.version() < 1) throw DraftInputs.invalid();
        return R.ok(drafts.cancel(actor.id(), id, decision.version()));
    }

    private static String read(HttpServletRequest request) {
        // Preserve duplicate keys for the strict draft decoder, and finish reading before locking the draft.
        try {
            byte[] bytes = request.getInputStream().readNBytes(MAX_BODY_BYTES + 1);
            if (bytes.length > MAX_BODY_BYTES) throw DraftInputs.invalid();
            return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
        } catch (IOException invalid) {
            throw DraftInputs.invalid();
        }
    }
}
