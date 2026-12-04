package com.easyshell.server.ai.extension.skill;

import com.easyshell.server.ai.extension.ExtensionService;
import com.easyshell.server.common.exception.BusinessException;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

@Service
public class SkillLifecycleService {
    private final ExtensionService registry;
    private final SkillImportService imports;
    private final Cache<String, PreparedUpdate> previews = Caffeine.newBuilder()
            .maximumSize(48).expireAfterWrite(Duration.ofMinutes(10)).build();

    public SkillLifecycleService(ExtensionService registry, SkillImportService imports) {
        this.registry = registry;
        this.imports = imports;
    }

    public record UpdatePreview(String token, SkillImportService.Snapshot skill) { }
    private record PreparedUpdate(Long actor, String id, long revision, SkillImportService.Snapshot skill) { }

    public UpdatePreview previewUpdate(Long actor, String id, long revision, String url) {
        var current = registry.managedSkill(actor, id);
        if (current.sourceUrl() == null) throw SkillDocument.invalid("SKILL_UPDATE_IDENTITY_INVALID");
        if (current.revision() != revision) throw new BusinessException(409, "SKILL_REVISION_CHANGED");
        var skill = imports.preview(url, current.name());
        var token = UUID.randomUUID().toString();
        previews.put(token, new PreparedUpdate(actor, id, revision, skill));
        return new UpdatePreview(token, skill);
    }

    public ExtensionService.Extension confirmUpdate(Long actor, String id, String token) {
        registry.requireAdmin(actor);
        var prepared = token == null ? null : previews.getIfPresent(token);
        if (prepared == null || !actor.equals(prepared.actor()) || !id.equals(prepared.id())
                || !previews.asMap().remove(token, prepared)) {
            throw new BusinessException(410, "SKILL_PREVIEW_EXPIRED");
        }
        var skill = prepared.skill();
        var definition = Map.<String, Object>of("name", skill.name(), "description", skill.description(),
                "content", skill.body(), "files", new TreeMap<>(skill.files()), "source", skill.source(),
                "autoDiscover", skill.autoDiscover(), "version", skill.version() == null ? "" : skill.version());
        return registry.updateImportedSkill(actor, id, prepared.revision(), skill.name(), skill.source(),
                skill.version(), definition);
    }
}
