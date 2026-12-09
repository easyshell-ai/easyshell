package com.easyshell.server.service.classification;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.security.LiteUserAccess;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.UUID;

import static com.easyshell.server.service.classification.RuleModels.*;

@Service
public class RuleTemplateService {
    private final JdbcTemplate jdbc;
    private final RuleRepository rules;
    private final LiteUserAccess users;

    public RuleTemplateService(JdbcTemplate jdbc, RuleRepository rules, LiteUserAccess users) {
        this.jdbc = jdbc;
        this.rules = rules;
        this.users = users;
    }

    @Transactional(readOnly = true)
    public List<SavedTemplate> list(long actor) {
        users.requireActive(actor);
        return jdbc.query("SELECT id,name,rule_json FROM cluster_rule_template WHERE actor_id=? ORDER BY name,id",
                (rs, row) -> new SavedTemplate(rs.getString("id"), rs.getString("name"),
                        rules.decode(rs.getString("rule_json"), RuleNode.class)), actor);
    }

    RuleNode requireRule(long actor, String id) {
        if (!RuleShellService.validId(id)) throw notFound();
        return jdbc.query("SELECT rule_json FROM cluster_rule_template WHERE id=? AND actor_id=?",
                        (rs, row) -> rules.decode(rs.getString(1), RuleNode.class), id, actor)
                .stream().findFirst().orElseThrow(RuleTemplateService::notFound);
    }

    @Transactional
    public SavedTemplate save(long actor, String id, TemplateDraft draft) {
        users.requireActive(actor);
        if (draft == null || draft.name() == null || draft.name().isBlank() || draft.name().length() > 128) {
            throw new BusinessException(400, "Invalid template name");
        }
        RuleEvaluator.validate(draft.rule());
        String name = draft.name().strip();
        String definition = rules.encode(draft.rule());
        try {
            if (id == null) {
                id = UUID.randomUUID().toString();
                jdbc.update("INSERT INTO cluster_rule_template(id,actor_id,name,rule_json) VALUES(?,?,?,?)",
                        id, actor, name, definition);
            } else if (!RuleShellService.validId(id) || jdbc.update("""
                    UPDATE cluster_rule_template SET name=?,rule_json=? WHERE id=? AND actor_id=?
                    """, name, definition, id, actor) == 0) {
                throw notFound();
            }
        } catch (DuplicateKeyException duplicate) {
            throw new BusinessException(409, "RULE_TEMPLATE_NAME_EXISTS", "A template with this name already exists");
        }
        return new SavedTemplate(id, name, draft.rule());
    }

    @Transactional
    public void delete(long actor, String id) {
        users.requireActive(actor);
        if (!RuleShellService.validId(id)
                || jdbc.update("DELETE FROM cluster_rule_template WHERE id=? AND actor_id=?", id, actor) == 0) {
            throw notFound();
        }
    }

    private static BusinessException notFound() {
        return new BusinessException(404, "Cluster rule template not found");
    }
}
