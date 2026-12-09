package com.easyshell.server.controller;

import com.easyshell.server.common.result.R;
import com.easyshell.server.model.vo.ClassificationPreviewVO;
import com.easyshell.server.security.ActiveUser;
import com.easyshell.server.security.CurrentUser;
import com.easyshell.server.service.classification.ClassificationPreviewService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/cluster")
@RequiredArgsConstructor
public class ClassificationPreviewController {
    private final ClassificationPreviewService previews;

    @GetMapping("/{id}/classification-preview")
    public R<ClassificationPreviewVO> preview(@PathVariable Long id, @RequestParam String template,
                                              @RequestParam(defaultValue = "1") int page,
                                              @RequestParam(defaultValue = "20") int size,
                                              @CurrentUser ActiveUser actor) {
        return R.ok(previews.preview(id, actor.id(), template, page, size));
    }
}
