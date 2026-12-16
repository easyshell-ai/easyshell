package com.easyshell.server.ai.activity;

import com.easyshell.server.common.result.R;
import com.easyshell.server.security.ActiveUser;
import com.easyshell.server.security.CurrentUser;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

@RestController
@PreAuthorize("hasRole('USER')")
@RequestMapping("/api/v1/ai/activity")
public class ActivityController {
    private final SiteRecords records;

    public ActivityController(SiteRecords records) { this.records = records; }

    @GetMapping("/domains")
    public R<List<SiteRecordReader.Domain>> domains(@CurrentUser ActiveUser actor) {
        return R.ok(records.domains(actor.id()));
    }

    @PostMapping("/search")
    public R<Map<String, Object>> search(@RequestBody Map<String, Object> query, @CurrentUser ActiveUser actor) {
        return R.ok(records.search(actor.id(), query, null, SiteReadContext.Origin.USER_API));
    }

    @GetMapping("/records/{ref}")
    public R<Map<String, Object>> read(@PathVariable String ref, @CurrentUser ActiveUser actor) {
        return R.ok(records.read(actor.id(), ref, SiteReadContext.Origin.USER_API));
    }
}
