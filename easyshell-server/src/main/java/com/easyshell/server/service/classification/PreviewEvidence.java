package com.easyshell.server.service.classification;

import com.easyshell.server.model.vo.ClassificationPreviewVO.Decision;
import com.easyshell.server.model.vo.ClassificationPreviewVO.Reason;
import com.easyshell.server.model.vo.ClassificationPreviewVO.Source;
import com.easyshell.server.model.vo.ClassificationPreviewVO.Template;
import com.easyshell.server.service.facts.HostFactsView;
import com.easyshell.server.service.facts.HostFactsView.Section;

import java.time.Instant;
import java.util.regex.Pattern;

record PreviewEvidence(Decision decision, Reason reason, Source source, Instant observedAt) {
    private static final Pattern DISTRIBUTION_ID = Pattern.compile("[a-z0-9._-]{1,32}");

    static PreviewEvidence evaluate(Template template, String agentId, long generation,
                                    HostFactsView view, Instant evaluatedAt) {
        if (generation <= 0 || view == null || !agentId.equals(view.agentId())
                || generation != view.generation() || view.sections() == null) {
            return unavailable();
        }

        String code = template == Template.UBUNTU ? "OS" : "PACKAGES";
        Source source = template == Template.UBUNTU ? Source.OS_RELEASE : Source.DPKG;
        Section evidence = null;
        for (Section section : view.sections()) {
            if (section != null && code.equals(section.code())) {
                if (evidence != null) return unavailable();
                evidence = section;
            }
        }
        if (evidence == null || evidence.state() == null) return unavailable();

        Instant observedAt = evidence.observedAt();
        boolean observed = observedAt != null && !observedAt.isAfter(evaluatedAt);
        return switch (evidence.state()) {
            case "STALE" -> new PreviewEvidence(Decision.UNKNOWN, Reason.EVIDENCE_STALE,
                    observed ? source : null, observed ? observedAt : null);
            case "UNSUPPORTED" -> new PreviewEvidence(Decision.UNKNOWN, Reason.SOURCE_UNSUPPORTED, null, null);
            case "COMPLETE" -> observed && evidence.facts() != null
                    ? decide(template, evidence, source) : unavailable();
            default -> unavailable();
        };
    }

    private static PreviewEvidence decide(Template template, Section section, Source source) {
        if (template == Template.UBUNTU) {
            String id = section.facts().get("distributionId");
            if (id == null || !DISTRIBUTION_ID.matcher(id).matches()) return unavailable();
            if ("ubuntu".equals(id)) {
                return new PreviewEvidence(Decision.MATCH, Reason.DISTRIBUTION_UBUNTU, source, section.observedAt());
            }
            return new PreviewEvidence(Decision.MISS, Reason.DISTRIBUTION_OTHER, source, section.observedAt());
        }

        String installed = section.facts().get("mysqlServerInstalled");
        if ("true".equals(installed)) {
            return new PreviewEvidence(Decision.MATCH, Reason.MYSQL_SERVER_INSTALLED, source, section.observedAt());
        }
        if ("false".equals(installed)) {
            return new PreviewEvidence(Decision.MISS, Reason.MYSQL_SERVER_NOT_INSTALLED, source, section.observedAt());
        }
        return unavailable();
    }

    private static PreviewEvidence unavailable() {
        return new PreviewEvidence(Decision.UNKNOWN, Reason.EVIDENCE_UNAVAILABLE, null, null);
    }
}
