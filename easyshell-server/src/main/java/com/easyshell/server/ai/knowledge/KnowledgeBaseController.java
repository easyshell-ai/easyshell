package com.easyshell.server.ai.knowledge;

import com.easyshell.server.common.result.R;
import com.easyshell.server.security.LiteUserAccess;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

import java.util.List;

/**
 * User-facing knowledge base management. System bases are readable by every user and cannot
 * be modified through this controller; user bases are owner-scoped and optionally restricted
 * to selected Agent keys.
 */
@RestController
@RequestMapping("/api/v1/knowledge")
@PreAuthorize("hasRole('USER')")
public class KnowledgeBaseController {
    private final KnowledgeBaseService knowledge;
    private final LiteUserAccess users;

    public KnowledgeBaseController(KnowledgeBaseService knowledge, LiteUserAccess users) {
        this.knowledge = knowledge;
        this.users = users;
    }

    @GetMapping("/bases")
    public R<List<KnowledgeBaseService.BaseView>> bases(Authentication auth) {
        return R.ok(knowledge.listBases(users.requireActive(auth).getId()));
    }

    @GetMapping("/search")
    public R<List<KnowledgeBaseService.SearchHit>> search(@RequestParam("query") String query,
                                                          @RequestParam(required = false) String knowledgeBaseId,
                                                          @RequestParam(defaultValue = "5") int topK,
                                                          Authentication auth) {
        // External callers have no trusted Agent context and cannot select an Agent role.
        return R.ok(knowledge.search(users.requireActive(auth).getId(), null, query, knowledgeBaseId, topK));
    }

    @PostMapping("/bases")
    public R<KnowledgeBaseService.BaseView> createBase(@RequestBody KnowledgeBaseService.BaseRequest request,
                                                       Authentication auth) {
        return R.ok(knowledge.createBase(users.requireActive(auth).getId(), request));
    }

    @PatchMapping("/bases/{baseId}")
    public R<KnowledgeBaseService.BaseView> updateBase(@PathVariable String baseId,
                                                       @RequestBody KnowledgeBaseService.BasePatch request,
                                                       Authentication auth) {
        return R.ok(knowledge.updateBase(users.requireActive(auth).getId(), baseId, request));
    }

    @DeleteMapping("/bases/{baseId}")
    public R<Void> deleteBase(@PathVariable String baseId, Authentication auth) {
        knowledge.deleteBase(users.requireActive(auth).getId(), baseId);
        return R.ok();
    }

    @GetMapping("/bases/{baseId}/entries")
    public R<KnowledgeBaseService.EntryPage> entries(@PathVariable String baseId,
                                                      @RequestParam(defaultValue = "0") int page,
                                                      @RequestParam(defaultValue = "50") int size,
                                                      @RequestParam(required = false) String query,
                                                      Authentication auth) {
        return R.ok(knowledge.listEntriesPage(users.requireActive(auth).getId(), baseId, page, size, query));
    }

    @GetMapping("/bases/{baseId}/entries/{entryId}")
    public R<KnowledgeBaseService.EntryView> readEntry(@PathVariable String baseId, @PathVariable String entryId,
                                                       Authentication auth) {
        return R.ok(knowledge.readEntry(users.requireActive(auth).getId(), baseId, entryId));
    }

    @PostMapping("/bases/{baseId}/entries")
    public R<KnowledgeBaseService.EntryView> createEntry(@PathVariable String baseId,
                                                         @RequestBody KnowledgeBaseService.EntryRequest request,
                                                         Authentication auth) {
        return R.ok(knowledge.createEntry(users.requireActive(auth).getId(), baseId, request));
    }

    @PatchMapping("/bases/{baseId}/entries/{entryId}")
    public R<KnowledgeBaseService.EntryView> updateEntry(@PathVariable String baseId,
                                                         @PathVariable String entryId,
                                                         @RequestBody KnowledgeBaseService.EntryPatch request,
                                                         Authentication auth) {
        return R.ok(knowledge.updateEntry(users.requireActive(auth).getId(), baseId, entryId, request));
    }

    @DeleteMapping("/bases/{baseId}/entries/{entryId}")
    public R<Void> deleteEntry(@PathVariable String baseId, @PathVariable String entryId,
                               Authentication auth) {
        knowledge.deleteEntry(users.requireActive(auth).getId(), baseId, entryId);
        return R.ok();
    }

    @PostMapping("/bases/{baseId}/import")
    public R<List<KnowledgeBaseService.EntryView>> importEntries(
            @PathVariable String baseId,
            @RequestBody KnowledgeBaseService.ImportRequest request,
            Authentication auth) {
        return R.ok(knowledge.importEntries(users.requireActive(auth).getId(), baseId, request));
    }

    @PostMapping("/bases/{baseId}/import/preview")
    public R<List<KnowledgeBaseService.ImportBlock>> previewImport(
            @PathVariable String baseId,
            @RequestBody KnowledgeBaseService.ImportRequest request,
            Authentication auth) {
        return R.ok(knowledge.previewImport(users.requireActive(auth).getId(), baseId, request));
    }
}
