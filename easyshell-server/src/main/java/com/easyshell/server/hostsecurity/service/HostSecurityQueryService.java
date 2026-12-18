package com.easyshell.server.hostsecurity.service;

import com.easyshell.server.ai.repository.AiChatSubmissionRepository;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.ai.service.AiChatRuns;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.hostsecurity.entity.HostSecurityFinding;
import com.easyshell.server.hostsecurity.entity.HostSecurityScan;
import com.easyshell.server.hostsecurity.entity.HostSecurityScanTarget;
import com.easyshell.server.hostsecurity.model.HostSecurityDisposition;
import com.easyshell.server.hostsecurity.model.HostSecurityLaunchState;
import com.easyshell.server.hostsecurity.model.HostSecurityScanStatus;
import com.easyshell.server.hostsecurity.model.HostSecuritySeverity;
import com.easyshell.server.hostsecurity.model.vo.HostSecurityFindingDetailVO;
import com.easyshell.server.hostsecurity.model.vo.HostSecurityFindingPageVO;
import com.easyshell.server.hostsecurity.model.vo.HostSecurityFindingSummaryVO;
import com.easyshell.server.hostsecurity.model.vo.HostSecurityObservationVO;
import com.easyshell.server.hostsecurity.model.vo.HostSecurityOverviewVO;
import com.easyshell.server.hostsecurity.model.vo.HostSecurityScanPageVO;
import com.easyshell.server.hostsecurity.model.vo.HostSecurityScanSummaryVO;
import com.easyshell.server.hostsecurity.model.vo.HostSecurityScanTargetBriefVO;
import com.easyshell.server.hostsecurity.model.vo.HostSecurityScanTargetVO;
import com.easyshell.server.hostsecurity.model.vo.HostSecurityScanVO;
import com.easyshell.server.hostsecurity.model.vo.HostSecurityVulnerabilityVO;
import com.easyshell.server.hostsecurity.model.vo.HostSecurityStateEventVO;
import com.easyshell.server.hostsecurity.notification.HostSecurityNotificationService;
import com.easyshell.server.hostsecurity.repository.HostSecurityFindingRepository;
import com.easyshell.server.hostsecurity.repository.HostSecurityObservationRepository;
import com.easyshell.server.hostsecurity.repository.HostSecurityScanRepository;
import com.easyshell.server.hostsecurity.repository.HostSecurityScanTargetRepository;
import com.easyshell.server.hostsecurity.repository.HostSecurityStateEventRepository;
import com.easyshell.server.model.entity.Agent;
import com.easyshell.server.repository.AgentRepository;
import com.easyshell.server.service.HostIdentityService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.dao.DataAccessException;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.OptionalLong;
import java.util.Set;
import java.util.stream.Stream;

/** Read projections for the security console; every active Lite account sees the same data. */
@Service
public class HostSecurityQueryService {
    private static final int MAX_PAGE_SIZE = 200;
    private static final int MAX_BRIEF_TARGETS = 5;
    private static final List<HostSecurityScanStatus> ACTIVE_STATUSES = List.of(
            HostSecurityScanStatus.PENDING, HostSecurityScanStatus.RUNNING, HostSecurityScanStatus.WAITING);

    private final HostSecurityScanRepository scans;
    private final HostSecurityScanTargetRepository targets;
    private final HostSecurityFindingRepository findings;
    private final HostSecurityObservationRepository observations;
    private final HostSecurityStateEventRepository stateEvents;
    private final ObjectMapper json;

    private AgentRepository agents;
    private HostIdentityService identities;
    private AiChatSubmissionRepository submissions;
    private AiChatRuns chatRuns;
    private JdbcTemplate jdbc;
    private SensitiveDataFilter sensitive;

    public HostSecurityQueryService(HostSecurityScanRepository scans,
                                    HostSecurityScanTargetRepository targets,
                                    HostSecurityFindingRepository findings,
                                    HostSecurityObservationRepository observations,
                                    HostSecurityStateEventRepository stateEvents,
                                    ObjectMapper json) {
        this.scans = scans;
        this.targets = targets;
        this.findings = findings;
        this.observations = observations;
        this.stateEvents = stateEvents;
        this.json = json;
    }

    @Autowired(required = false)
    public void setAgents(AgentRepository agents) {
        this.agents = agents;
    }

    @Autowired(required = false)
    public void setIdentities(HostIdentityService identities) {
        this.identities = identities;
    }

    @Autowired(required = false)
    public void setSubmissions(AiChatSubmissionRepository submissions) {
        this.submissions = submissions;
    }

    @Autowired(required = false)
    public void setChatRuns(@Lazy AiChatRuns chatRuns) {
        this.chatRuns = chatRuns;
    }

    @Autowired(required = false)
    public void setJdbc(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Autowired(required = false)
    public void setSensitive(SensitiveDataFilter sensitive) {
        this.sensitive = sensitive;
    }

    public List<HostSecurityVulnerabilityVO> vulnerabilities(String keyword, String severity, int limit) {
        String normalizedKeyword = keyword == null ? "" : keyword.trim().toLowerCase(Locale.ROOT);
        int safeLimit = Math.min(Math.max(limit, 1), 200);
        List<VulnerabilityFact> facts = new ArrayList<>();
        try {
            facts = jdbc.query("SELECT id,title,severity,agent_id,references_json,last_seen_at "
                            + "FROM host_security_finding WHERE references_json IS NOT NULL "
                            + "OR title LIKE '%CVE-%' ORDER BY last_seen_at DESC LIMIT 2000",
                    (rs, n) -> new VulnerabilityFact(rs.getLong(1), rs.getString(2),
                            parseSeverity(rs.getString(3)), rs.getString(4), rs.getString(5),
                            rs.getObject(6, LocalDateTime.class)));
        } catch (RuntimeException unavailable) {
            return List.of();
        }
        java.util.regex.Pattern cvePattern = java.util.regex.Pattern.compile("CVE-\\d{4}-\\d{4,}");
        Map<String, Aggregate> byCve = new LinkedHashMap<>();
        for (VulnerabilityFact fact : facts) {
            var matches = cvePattern.matcher((fact.title == null ? "" : fact.title) + " "
                    + (fact.references == null ? "" : fact.references));
            Set<String> seen = new LinkedHashSet<>();
            while (matches.find()) {
                String cve = matches.group().toUpperCase(Locale.ROOT);
                if (!seen.add(cve)) continue;
                if (!normalizedKeyword.isEmpty()
                        && !cve.toLowerCase(Locale.ROOT).contains(normalizedKeyword)
                        && !(fact.title != null && fact.title.toLowerCase(Locale.ROOT).contains(normalizedKeyword))) {
                    continue;
                }
                Aggregate aggregate = byCve.computeIfAbsent(cve, key -> new Aggregate(key, fact.title));
                aggregate.add(fact);
            }
        }
        return byCve.values().stream()
                .filter(item -> severity == null || severity.isBlank()
                        || item.severity != null && item.severity.name().equalsIgnoreCase(severity.trim()))
                .sorted((a, b) -> {
                    int bySeverity = Integer.compare(severityRank(b.severity), severityRank(a.severity));
                    if (bySeverity != 0) return bySeverity;
                    int byHosts = Long.compare(b.hosts.size(), a.hosts.size());
                    return byHosts != 0 ? byHosts : a.cve.compareTo(b.cve);
                })
                .limit(safeLimit)
                .map(Aggregate::view)
                .toList();
    }

    private static int severityRank(com.easyshell.server.hostsecurity.model.HostSecuritySeverity severity) {
        if (severity == null) return 0;
        return switch (severity) {
            case HIGH -> 3;
            case MEDIUM -> 2;
            case LOW -> 1;
        };
    }

    private record VulnerabilityFact(long id, String title,
                                     com.easyshell.server.hostsecurity.model.HostSecuritySeverity severity,
                                     String agentId, String references, LocalDateTime lastSeenAt) { }

    private static final class Aggregate {
        private final String cve;
        private String title;
        private com.easyshell.server.hostsecurity.model.HostSecuritySeverity severity;
        private final Set<String> hosts = new LinkedHashSet<>();
        private final Set<Long> findingSet = new LinkedHashSet<>();
        private final List<Long> findingIds = new ArrayList<>();
        private LocalDateTime lastSeenAt;

        private Aggregate(String cve, String title) {
            this.cve = cve;
            this.title = title;
        }

        private void add(VulnerabilityFact fact) {
            if (severityRank(fact.severity) > severityRank(severity)) {
                severity = fact.severity;
                if (fact.title != null && !fact.title.isBlank()) title = fact.title;
            }
            if (fact.agentId != null && !fact.agentId.isBlank()) hosts.add(fact.agentId);
            if (findingSet.add(fact.id) && findingIds.size() < 20) findingIds.add(fact.id);
            if (fact.lastSeenAt != null && (lastSeenAt == null || fact.lastSeenAt.isAfter(lastSeenAt))) {
                lastSeenAt = fact.lastSeenAt;
            }
        }

        private HostSecurityVulnerabilityVO view() {
            return new HostSecurityVulnerabilityVO(cve, title, severity, findingSet.size(), hosts.size(),
                    List.copyOf(findingIds), "https://nvd.nist.gov/vuln/detail/" + cve, lastSeenAt);
        }
    }

    public HostSecurityScanVO scanDetail(HostSecurityScan scan, Long viewerId) {
        List<HostSecurityScanTarget> rawTargets = targets.findByScanId(scan.getId());
        if (rawTargets == null) rawTargets = List.of();
        JsonNode reqNode = HostSecurityJson.readTree(json, scan.getRequestSnapshotJson());
        JsonNode defNode = HostSecurityJson.readTree(json, scan.getDefinitionSnapshotJson());

        Map<String, SnapshotHost> snapshotHosts = parseSnapshotHosts(defNode);
        Map<String, Agent> agentMap = loadAgents(rawTargets.stream()
                .map(t -> t.getId().getAgentId()).toList());
        Map<String, Long> generations = loadGenerations(rawTargets.stream()
                .filter(t -> t.getId().getGeneration() != null).map(t -> t.getId().getAgentId()));

        List<HostSecurityScanTargetVO> targetViews = rawTargets.stream().map(target -> {
            String agentId = target.getId().getAgentId();
            Agent agent = agentId == null ? null : agentMap.get(agentId);
            SnapshotHost snap = agentId == null ? null : snapshotHosts.get(agentId);
            return HostSecurityScanTargetVO.from(
                    target,
                    agent == null ? null : blankToNull(agent.getHostname()),
                    HostSecurityScanService.effectiveIp(agent),
                    agent == null ? null : Integer.valueOf(1).equals(agent.getStatus()),
                    snap == null ? null : snap.hostname(),
                    snap == null ? null : snap.ip(),
                    isGenerationCurrent(generations, agentId, target.getId().getGeneration()));
        }).toList();

        long observationCount = observations.countByScanId(scan.getId());
        var launch = ScanLaunchFacts.resolve(scan, observationCount, submissions, chatRuns, jdbc);
        boolean unknown = launch.state() == HostSecurityLaunchState.UNKNOWN;
        var progress = unknown || jdbc == null ? null : HostSecurityProgress.read(List.of(scan), jdbc, sensitive).get(scan.getId());
        boolean owner = viewerId != null && viewerId.equals(scan.getActorUserId());
        boolean canResume = !unknown && owner && submissions != null
                && HostSecurityScanService.retryableAttempt(jdbc, scan, scan.getAiRunId(), null)
                && (chatRuns == null || chatRuns.activeRunId(scan.getAiSessionId()) == null)
                && submissions.find(viewerId, HostSecurityJson.sha256(HostSecurityScanService.retryKey(scan.getId(), scan.getAiRunId())))
                        .isEmpty();

        return HostSecurityScanVO.builder()
                .id(scan.getId())
                .scanType(scan.getScanType())
                .actorUserId(scan.getActorUserId())
                .aiSessionId(scan.getAiSessionId())
                .aiRunId(launch.runId())
                .aiTurnId(unknown ? null : scan.getAiTurnId())
                .firstAiRunId(scan.getFirstAiRunId())
                .firstAiTurnId(scan.getFirstAiTurnId())
                .status(scan.getStatus())
                .launchState(launch.state())
                .canStart(owner && launch.canStart())
                .canStop(owner && launch.canStop())
                .canResume(canResume)
                .coverage(scan.getCoverage())
                .objective(textField(reqNode, "objective"))
                .scope(textField(reqNode, "scope"))
                .aiSummary(scan.getAiSummary())
                .requestSnapshot(reqNode)
                .definitionSnapshot(defNode)
                .targets(targetViews)
                .findingCount(observations.countDistinctFindingIdsByScanId(scan.getId()))
                .observationCount(observationCount)
                .scheduledTaskId(scan.getScheduledTaskId())
                .occurrenceId(scan.getOccurrenceId())
                .reportState(scan.getReportState())
                .notificationState(notificationState(scan))
                .latestStep(progress == null ? null : progress.latestStep())
                .waiting(progress == null ? null : progress.waiting())
                .inFlightTasks(progress == null ? 0 : progress.inFlightTasks())
                .createdAt(scan.getCreatedAt())
                .startedAt(scan.getStartedAt())
                .finishedAt(scan.getFinishedAt())
                .updatedAt(scan.getUpdatedAt())
                .version(scan.getVersion())
                .build();
    }

    private String notificationState(HostSecurityScan scan) {
        try {
            String verified = HostSecurityNotificationService.verifiedScanState(jdbc, scan.getId());
            // A cached state without any supporting rows is different from a scan that never notified.
            return verified == null && scan.getNotificationState() != null ? "UNKNOWN" : verified;
        } catch (DataAccessException unavailable) {
            return "UNKNOWN";
        }
    }

    public HostSecurityScanPageVO scans(String status, Boolean active, int page, int size, Long viewerId) {
        int safePage = Math.max(page, 0);
        int safeSize = Math.min(Math.max(size, 1), MAX_PAGE_SIZE);
        HostSecurityScanStatus statusFilter = parseScanStatus(status);
        PageRequest request = PageRequest.of(safePage, safeSize,
                Sort.by(Sort.Direction.DESC, "createdAt").and(Sort.by(Sort.Direction.DESC, "id")));
        Page<HostSecurityScan> result;
        if (Boolean.TRUE.equals(active) && statusFilter == null) {
            result = scans.findByStatusIn(ACTIVE_STATUSES, request);
        } else {
            result = scans.search(statusFilter, request);
        }

        List<Long> scanIds = result.getContent().stream().map(HostSecurityScan::getId).toList();
        Map<Long, Long> targetCounts = scanIds.isEmpty()
                ? Map.of() : counts(targets.countByScanIdIn(scanIds));
        Map<Long, Long> findingCounts = scanIds.isEmpty()
                ? Map.of() : counts(observations.countDistinctFindingIdsByScanIds(scanIds));

        Map<Long, List<HostSecurityScanTarget>> targetsByScan = new HashMap<>();
        Set<String> allAgentIds = new LinkedHashSet<>();
        if (!scanIds.isEmpty()) {
            List<HostSecurityScanTarget> batchTargets = targets.findByScanIdIn(scanIds);
            if (batchTargets != null) {
                for (HostSecurityScanTarget t : batchTargets) {
                    targetsByScan.computeIfAbsent(t.getId().getScanId(), k -> new ArrayList<>()).add(t);
                    allAgentIds.add(t.getId().getAgentId());
                }
            }
        }
        Map<String, Agent> agentMap = loadAgents(allAgentIds);
        var launches = ScanLaunchFacts.page(result.getContent(), chatRuns, jdbc);
        var visibleProgress = result.getContent().stream().filter(scan -> scan.getStatus() != null
                && !scan.getStatus().terminal() && launches.get(scan.getId()).state() != HostSecurityLaunchState.UNKNOWN).toList();
        Map<Long, HostSecurityProgress.View> progress = visibleProgress.isEmpty() || jdbc == null
                ? Map.of() : HostSecurityProgress.read(visibleProgress, jdbc, sensitive);

        List<HostSecurityScanSummaryVO> items = result.getContent().stream().map(scan -> {
            JsonNode reqNode = HostSecurityJson.readTree(json, scan.getRequestSnapshotJson());
            JsonNode defNode = HostSecurityJson.readTree(json, scan.getDefinitionSnapshotJson());
            Map<String, SnapshotHost> snapshotHosts = parseSnapshotHosts(defNode);
            long fCount = findingCounts.getOrDefault(scan.getId(), 0L);
            var launch = launches.get(scan.getId());
            boolean owner = viewerId != null && viewerId.equals(scan.getActorUserId());
            List<HostSecurityScanTarget> sTargets = targetsByScan.getOrDefault(scan.getId(), List.of());
            List<HostSecurityScanTargetBriefVO> briefs = sTargets.stream()
                    .limit(MAX_BRIEF_TARGETS)
                    .map(t -> {
                        String aid = t.getId().getAgentId();
                        Agent a = agentMap.get(aid);
                        SnapshotHost snap = snapshotHosts.get(aid);
                        String hostname = a != null && blankToNull(a.getHostname()) != null
                                ? blankToNull(a.getHostname())
                                : (snap == null ? null : snap.hostname());
                        String ip = HostSecurityScanService.effectiveIp(a) != null
                                ? HostSecurityScanService.effectiveIp(a)
                                : (snap == null ? null : snap.ip());
                        Boolean online = a == null ? null : Integer.valueOf(1).equals(a.getStatus());
                        return new HostSecurityScanTargetBriefVO(aid, hostname, ip, online);
                    })
                    .toList();
            var activity = progress.get(scan.getId());
            return new HostSecurityScanSummaryVO(
                    scan.getId(),
                    scan.getScanType(),
                    scan.getActorUserId(),
                    scan.getStatus(),
                    scan.getCoverage(),
                    scan.getCreatedAt(),
                    scan.getStartedAt(),
                    scan.getFinishedAt(),
                    targetCounts.getOrDefault(scan.getId(), (long) sTargets.size()),
                    fCount,
                    scan.getAiSessionId(),
                    launch.runId(),
                    textField(reqNode, "objective"),
                    launch.state(),
                    owner && launch.canStart(),
                    owner && launch.canStop(),
                    scan.getScheduledTaskId(),
                    scan.getReportState(),
                    scan.getUpdatedAt(),
                    activity == null ? null : activity.latestStep(),
                    activity == null ? null : activity.waiting(),
                    briefs);
        }).toList();
        return new HostSecurityScanPageVO(items, result.getNumber(), result.getSize(),
                result.getTotalElements(), result.getTotalPages());
    }

    public HostSecurityFindingPageVO findings(String severity, String status, String host,
                                              String keyword, Long scanId, int page, int size) {
        int safePage = Math.max(page, 0);
        int safeSize = Math.min(Math.max(size, 1), MAX_PAGE_SIZE);
        HostSecuritySeverity severityFilter = parseSeverity(severity);
        HostSecurityDisposition dispositionFilter = parseDisposition(status);
        String hostFilter = blankToNull(host);
        String keywordFilter = blankToNull(keyword);
        String keywordPattern = keywordFilter == null ? null : "%" + keywordFilter.toLowerCase(Locale.ROOT) + "%";
        PageRequest request = PageRequest.of(safePage, safeSize,
                Sort.by(Sort.Direction.DESC, "lastSeenAt").and(Sort.by(Sort.Direction.DESC, "id")));

        Page<HostSecurityFinding> result;
        if (hostFilter != null && agents != null) {
            String hostLike = "%" + hostFilter.toLowerCase(Locale.ROOT) + "%";
            List<String> matchedIds = agents.findIdsMatching(hostLike);
            List<String> safeIds = (matchedIds == null || matchedIds.isEmpty())
                    ? List.of("__no_matching_agent__") : matchedIds;
            result = findings.searchByHostMatch(severityFilter, dispositionFilter,
                    hostLike, safeIds, scanId, keywordPattern, request);
        } else {
            result = findings.search(severityFilter, dispositionFilter,
                    hostFilter, scanId, keywordPattern, request);
        }

        Map<String, Agent> agentMap = loadAgents(result.getContent().stream()
                .map(HostSecurityFinding::getAgentId).toList());
        Map<String, Long> generations = loadGenerations(result.getContent().stream()
                .filter(f -> f.getGeneration() != null).map(HostSecurityFinding::getAgentId));

        List<HostSecurityFindingSummaryVO> summaries = result.getContent().stream().map(finding -> {
            String agentId = finding.getAgentId();
            Agent agent = agentId == null ? null : agentMap.get(agentId);
            return HostSecurityFindingSummaryVO.from(
                    finding,
                    agent == null ? null : blankToNull(agent.getHostname()),
                    HostSecurityScanService.effectiveIp(agent),
                    agent == null ? null : Integer.valueOf(1).equals(agent.getStatus()),
                    isGenerationCurrent(generations, agentId, finding.getGeneration()));
        }).toList();

        return new HostSecurityFindingPageVO(summaries,
                result.getNumber(), result.getSize(), result.getTotalElements(), result.getTotalPages());
    }

    public HostSecurityFindingDetailVO findingDetail(HostSecurityFinding finding) {
        Agent agent = agents == null || finding.getAgentId() == null
                ? null : agents.findById(finding.getAgentId()).orElse(null);
        return HostSecurityFindingDetailVO.builder()
                .id(finding.getId())
                .fingerprint(finding.getFingerprint())
                .agentId(finding.getAgentId())
                .generation(finding.getGeneration())
                .hostname(agent == null ? null : blankToNull(agent.getHostname()))
                .hostIp(HostSecurityScanService.effectiveIp(agent))
                .hostOnline(agent == null ? null : Integer.valueOf(1).equals(agent.getStatus()))
                .generationCurrent(isGenerationCurrent(finding.getAgentId(), finding.getGeneration()))
                .assetKey(finding.getAssetKey())
                .location(finding.getLocation())
                .severity(finding.getSeverity())
                .type(finding.getType())
                .confidence(finding.getConfidence())
                .disposition(finding.getDisposition())
                .title(finding.getTitle())
                .description(finding.getDescription())
                .attackScenario(finding.getAttackScenario())
                .severityRationale(finding.getSeverityRationale())
                .verification(HostSecurityJson.readTree(json, finding.getVerificationJson()))
                .remediation(HostSecurityJson.readTree(json, finding.getRemediationJson()))
                .references(HostSecurityJson.readTree(json, finding.getReferencesJson()))
                .firstSeenAt(finding.getFirstSeenAt())
                .lastSeenAt(finding.getLastSeenAt())
                .resolvedAt(finding.getResolvedAt())
                .acceptedUntil(finding.getAcceptedUntil())
                .createdBy(finding.getCreatedBy())
                .createdAt(finding.getCreatedAt())
                .updatedAt(finding.getUpdatedAt())
                .version(finding.getVersion())
                .observations(observations.findByFindingIdOrderByReceivedAtDescIdDesc(finding.getId())
                        .stream().map(HostSecurityObservationVO::from).toList())
                .stateEvents(stateEvents.findByFindingIdOrderByCreatedAtAscIdAsc(finding.getId())
                        .stream().map(HostSecurityStateEventVO::from).toList())
                .build();
    }

    public HostSecurityOverviewVO overview() {
        Map<String, Long> bySeverity = new LinkedHashMap<>();
        for (HostSecuritySeverity severity : HostSecuritySeverity.values()) bySeverity.put(severity.name(), 0L);
        for (Object[] row : findings.countGroupedBySeverity()) {
            bySeverity.put(((HostSecuritySeverity) row[0]).name(), ((Number) row[1]).longValue());
        }
        Map<String, Long> byDisposition = new LinkedHashMap<>();
        for (HostSecurityDisposition disposition : HostSecurityDisposition.values()) {
            byDisposition.put(disposition.name(), 0L);
        }
        long unresolved = 0;
        for (Object[] row : findings.countGroupedByDisposition()) {
            HostSecurityDisposition disposition = (HostSecurityDisposition) row[0];
            long count = ((Number) row[1]).longValue();
            byDisposition.put(disposition.name(), count);
            if (disposition.unresolved()) unresolved += count;
        }
        long activeScans = scans.countByStatusIn(ACTIVE_STATUSES);
        return new HostSecurityOverviewVO(findings.count(), unresolved, activeScans, bySeverity, byDisposition);
    }

    private record SnapshotHost(String hostname, String ip) {
    }

    private static Map<String, SnapshotHost> parseSnapshotHosts(JsonNode defNode) {
        if (defNode == null || !defNode.isObject()) return Map.of();
        JsonNode targetsNode = defNode.get("targets");
        if (targetsNode == null || !targetsNode.isArray()) return Map.of();
        Map<String, SnapshotHost> map = new HashMap<>();
        for (JsonNode item : targetsNode) {
            if (item == null || !item.isObject()) continue;
            String agentId = textField(item, "agentId");
            if (agentId == null) continue;
            map.put(agentId, new SnapshotHost(textField(item, "hostname"), textField(item, "ip")));
        }
        return map;
    }

    private static String textField(JsonNode node, String field) {
        if (node == null || !node.isObject()) return null;
        JsonNode v = node.get(field);
        return v == null || v.isNull() || !v.isTextual() ? null : blankToNull(v.asText());
    }

    private Boolean isGenerationCurrent(String agentId, Long generation) {
        if (identities == null || agentId == null || generation == null) return null;
        OptionalLong active = identities.activeGeneration(agentId);
        return active.isPresent() && active.getAsLong() == generation;
    }

    private Map<String, Long> loadGenerations(Stream<String> agentIds) {
        if (identities == null) return Map.of();
        List<String> ids = agentIds.filter(id -> id != null && !id.isBlank()).distinct().toList();
        return ids.isEmpty() ? Map.of() : identities.activeGenerations(ids);
    }

    private Boolean isGenerationCurrent(Map<String, Long> generations, String agentId, Long generation) {
        if (identities == null || agentId == null || generation == null) return null;
        return generation.equals(generations.get(agentId));
    }

    private Map<String, Agent> loadAgents(Collection<String> agentIds) {
        if (agents == null || agentIds == null || agentIds.isEmpty()) return Map.of();
        Set<String> unique = new LinkedHashSet<>();
        for (String id : agentIds) if (id != null && !id.isBlank()) unique.add(id);
        if (unique.isEmpty()) return Map.of();
        Map<String, Agent> map = new HashMap<>();
        Iterable<Agent> loaded = agents.findAllById(unique);
        if (loaded != null) {
            for (Agent agent : loaded) {
                if (agent != null && agent.getId() != null) map.put(agent.getId(), agent);
            }
        }
        return map;
    }

    private static HostSecurityScanStatus parseScanStatus(String value) {
        String normalized = blankToNull(value);
        if (normalized == null) return null;
        try {
            return HostSecurityScanStatus.valueOf(normalized.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException invalid) {
            throw new BusinessException(400, "Unsupported status filter");
        }
    }

    private static Map<Long, Long> counts(List<Object[]> rows) {
        Map<Long, Long> counts = new LinkedHashMap<>();
        if (rows == null) return counts;
        for (Object[] row : rows) {
            if (row == null || row.length < 2 || row[0] == null || row[1] == null) continue;
            counts.put(((Number) row[0]).longValue(), ((Number) row[1]).longValue());
        }
        return counts;
    }

    private static HostSecuritySeverity parseSeverity(String value) {
        String normalized = blankToNull(value);
        if (normalized == null) return null;
        try {
            return HostSecuritySeverity.valueOf(normalized.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException invalid) {
            throw new BusinessException(400, "Unsupported severity filter");
        }
    }

    private static HostSecurityDisposition parseDisposition(String value) {
        String normalized = blankToNull(value);
        if (normalized == null) return null;
        try {
            return HostSecurityDisposition.valueOf(normalized.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException invalid) {
            throw new BusinessException(400, "Unsupported status filter");
        }
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }
}
