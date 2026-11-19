package com.easyshell.server.ai.controller;

import com.easyshell.server.security.AuditUsers;
import com.easyshell.server.ai.model.dto.AiRiskAssessRequest;
import com.easyshell.server.ai.model.dto.AiRiskRulesSaveRequest;
import com.easyshell.server.ai.model.vo.AiRiskRulesVO;
import com.easyshell.server.ai.model.vo.RiskAssessment;
import com.easyshell.server.ai.risk.CommandRiskEngine;
import com.easyshell.server.ai.config.AgenticConfigService;
import com.easyshell.server.common.result.R;
import com.easyshell.server.model.entity.SystemConfig;
import com.easyshell.server.repository.SystemConfigRepository;
import com.easyshell.server.service.AuditLogService;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@Slf4j
@RestController
@RequestMapping("/api/v1/ai/risk")
@RequiredArgsConstructor
public class AiRiskController {

    private final SystemConfigRepository systemConfigRepository;
    private final CommandRiskEngine riskEngine;
    private final AuditLogService auditLogService;
    private final ObjectMapper objectMapper;
    private final AgenticConfigService config;

    @GetMapping("/rules")
    public R<AiRiskRulesVO> getRules() {
        AiRiskRulesVO rules = AiRiskRulesVO.builder()
                .bannedCommands(riskEngine.getCustomBannedPatterns())
                .highCommands(riskEngine.getCustomHighCommands())
                .lowCommands(riskEngine.getCustomLowCommands())
                .lowCompoundCommands(riskEngine.getCustomLowCompoundCommands())
                .defaultBannedCommands(List.copyOf(riskEngine.getDefaultBannedPatterns()))
                .defaultHighCommands(List.copyOf(riskEngine.getDefaultHighCommands()))
                .defaultLowCommands(List.copyOf(riskEngine.getDefaultLowCommands()))
                .defaultLowCompoundCommands(List.copyOf(riskEngine.getDefaultLowCompoundCommands()))
                .builtinFromDeployment(riskEngine.builtinFromDeployment())
                .build();
        return R.ok(rules);
    }

    @PutMapping("/rules")
    public R<Void> saveRules(@Valid @RequestBody AiRiskRulesSaveRequest request,
                             Authentication auth, HttpServletRequest httpRequest) {
        Long userId = (Long) auth.getPrincipal();

        try {
            if (request.getBannedCommands() != null) {
                saveRuleConfig("ai.risk.banned-commands",
                        objectMapper.writeValueAsString(validateRules(request.getBannedCommands())),
                        "封禁命令列表（JSON 数组）");
            }
            if (request.getHighCommands() != null) {
                saveRuleConfig("ai.risk.high-commands",
                        objectMapper.writeValueAsString(validateRules(request.getHighCommands())),
                        "高危命令列表（JSON 数组）");
            }
            if (request.getLowCommands() != null) {
                saveRuleConfig("ai.risk.low-commands",
                        objectMapper.writeValueAsString(validateRules(request.getLowCommands())),
                        "低风险命令列表（JSON 数组）");
            }
            if (request.getLowCompoundCommands() != null) {
                saveRuleConfig("ai.risk.low-compound-commands",
                        objectMapper.writeValueAsString(validateRules(request.getLowCompoundCommands())),
                        "低风险复合命令前缀（JSON 数组）");
            }
        } catch (Exception e) {
            log.error("Failed to serialize risk rules", e);
            return R.fail(500, "保存失败: " + e.getMessage());
        }

        auditLogService.log(userId, AuditUsers.name(auth), "UPDATE_RISK_RULES", "ai_risk",
                null, "更新命令风险规则", httpRequest.getRemoteAddr(), "success");

        return R.ok();
    }

    @PostMapping("/assess")
    public R<RiskAssessment> assessScript(@Valid @RequestBody AiRiskAssessRequest request) {
        RiskAssessment assessment = riskEngine.assessScript(request.getScriptContent());
        return R.ok(assessment);
    }

    private List<String> validateRules(List<String> rules) {
        java.util.LinkedHashSet<String> normalized = new java.util.LinkedHashSet<>();
        for (String raw : rules) {
            if (raw == null) continue;
            String rule = raw.trim();
            if (rule.isEmpty()) continue;
            if (rule.length() > 512) throw new com.easyshell.server.common.exception.BusinessException(400, "风险规则过长");
            if (rule.contains("\n") || rule.contains("\r")) {
                throw new com.easyshell.server.common.exception.BusinessException(400, "风险规则不能包含换行");
            }
            normalized.add(rule);
        }
        if (normalized.size() > 500) throw new com.easyshell.server.common.exception.BusinessException(400, "风险规则数量过多");
        return List.copyOf(normalized);
    }

    private void saveRuleConfig(String key, String value, String description) {
        SystemConfig config = systemConfigRepository.findByConfigKey(key).orElse(null);
        if (config != null) {
            config.setConfigValue(value);
        } else {
            config = new SystemConfig();
            config.setConfigKey(key);
            config.setConfigValue(value);
            config.setDescription(description);
            config.setConfigGroup("ai-risk");
        }
        systemConfigRepository.save(config);
        this.config.invalidate(key);
    }
}
