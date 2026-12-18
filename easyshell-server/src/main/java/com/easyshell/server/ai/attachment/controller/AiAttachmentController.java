package com.easyshell.server.ai.attachment.controller;

import com.easyshell.server.ai.attachment.AttachmentLibrary;
import com.easyshell.server.ai.attachment.AttachmentService;
import com.easyshell.server.common.result.R;
import com.easyshell.server.security.LiteUserAccess;
import lombok.RequiredArgsConstructor;
import org.springframework.core.io.InputStreamResource;
import org.springframework.core.io.Resource;
import org.springframework.http.*;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import java.nio.charset.StandardCharsets;

@RestController
@RequestMapping("/api/v1/ai/chat/attachments")
@PreAuthorize("hasRole('USER')")
@RequiredArgsConstructor
public class AiAttachmentController {
    private final AttachmentService attachments;
    private final LiteUserAccess users;
    private final AttachmentLibrary library;

    @GetMapping("/mine")
    public R<AttachmentLibrary.Page> mine(@RequestParam(defaultValue = "") String query,
            @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "20") int limit,
            Authentication authentication) {
        return R.ok(library.list(users.requireActive(authentication).getId(), query, page, limit));
    }

    @DeleteMapping("/mine/{id}")
    public R<Void> deleteUnused(@PathVariable String id, Authentication authentication) {
        library.deleteUnused(users.requireActive(authentication).getId(), id);
        return R.ok();
    }

    @PostMapping(consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public R<AttachmentService.View> upload(@RequestPart("file") MultipartFile file,
            @RequestParam(value = "sessionId", required = false) String sessionId, Authentication authentication) {
        return R.ok(attachments.upload(file, sessionId, users.requireActive(authentication).getId()));
    }

    @GetMapping("/{id}")
    public R<AttachmentService.View> read(@PathVariable("id") String id, Authentication authentication) {
        return R.ok(attachments.read(id, users.requireActive(authentication).getId()));
    }

    @GetMapping("/{id}/download")
    public ResponseEntity<Resource> download(@PathVariable("id") String id, Authentication authentication) {
        var download = attachments.download(id, users.requireActive(authentication).getId());
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_OCTET_STREAM)
                .contentLength(download.sizeBytes())
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment()
                        .filename(download.name(), StandardCharsets.UTF_8).build().toString())
                .header(HttpHeaders.CACHE_CONTROL, "no-store")
                .header("X-Content-Type-Options", "nosniff")
                .body(new InputStreamResource(download.stream()));
    }
}
