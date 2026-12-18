package com.easyshell.server.service.impl;

import com.easyshell.server.common.time.StorageTime;
import com.easyshell.server.model.entity.Agent;
import com.easyshell.server.model.vo.HostCredentialVO;
import com.easyshell.server.service.AgentRuntimeService;
import com.easyshell.server.service.CurrentHostMetrics;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.BeanPropertyRowMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

/** Read-only saved target presentation. Installation ownership for operations is checked separately. */
@Component
@RequiredArgsConstructor
public class SavedHostTargets {
    private static final int AGENT_BATCH = 1_000;
    private final JdbcTemplate jdbc;
    private final AgentRuntimeService runtime;

    // Rank only resolvable links on the current revision. Installed uniqueness spans all revisions.
    private static final String TARGETS = """
            SELECT c.id,c.ip,c.ssh_port,c.ssh_username,c.auth_type,c.host_name,c.provision_status,
                   c.created_at,c.updated_at,c.archived_at,c.target_revision,c.eligible_revision,c.inspected_at,
                   c.bootstrap_session_id,c.host_key_sha256,p.id AS attempt_id,p.operation,p.summary,
                   binding.agent_id,installed.credential_id AS unique_install
            FROM host_credential c
            LEFT JOIN host_provision_attempt p ON p.id=c.latest_attempt_id
            LEFT JOIN (
                SELECT i.credential_id,a.id AS agent_id,
                       ROW_NUMBER() OVER (PARTITION BY i.credential_id ORDER BY i.created_at DESC,i.id DESC) AS rn
                FROM host_managed_install i
                JOIN host_credential target ON target.id=i.credential_id AND target.target_revision=i.target_revision
                JOIN agent a ON a.id=i.agent_id
                  AND OCTET_LENGTH(a.id)=OCTET_LENGTH(i.agent_id)
                  AND CAST(a.id AS BINARY(256))=CAST(i.agent_id AS BINARY(256))
                WHERE i.lifecycle IN ('INSTALLED','PREPARED','OPERATING','UNKNOWN','UNINSTALLED_RESIDUALS')
            ) binding ON binding.credential_id=c.id AND binding.rn=1
            LEFT JOIN (
                SELECT credential_id FROM host_managed_install WHERE lifecycle='INSTALLED'
                GROUP BY credential_id HAVING COUNT(*)=1
            ) installed ON installed.credential_id=c.id
            ORDER BY c.created_at DESC
            """;

    private static final String AGENTS = """
            SELECT id,status,hostname,os,arch,kernel,cpu_model,cpu_cores,mem_total,agent_version,
                   cpu_usage,mem_usage,disk_usage,metric_sample_id,metric_generation,metric_sampled_at,metric_received_at,
                   last_heartbeat,registered_at,lifecycle_state,runtime_json,runtime_generation
            FROM agent WHERE id IN (:ids)
            """;

    private record Target(String agentId, HostCredentialVO.HostCredentialVOBuilder fields) {}

    @Transactional(readOnly = true)
    public List<HostCredentialVO> list() {
        var targets = jdbc.query(TARGETS, (rs, row) -> new Target(rs.getString("agent_id"), HostCredentialVO.builder()
                .id(rs.getLong("id")).ip(rs.getString("ip")).sshPort(rs.getInt("ssh_port"))
                .sshUsername(rs.getString("ssh_username")).authType(rs.getString("auth_type"))
                .hostName(rs.getString("host_name")).provisionStatus(rs.getString("provision_status")).provisionLog("")
                .latestAttemptId(rs.getString("attempt_id")).latestAttemptOperation(rs.getString("operation"))
                .attemptSummary(rs.getString("summary")).archived(rs.getObject("archived_at") != null)
                .targetRevision(rs.getLong("target_revision")).eligibleRevision(rs.getObject("eligible_revision", Long.class))
                .inspectedAt(Objects.toString(rs.getObject("inspected_at"), null))
                .managedInstallAvailable(rs.getObject("unique_install") != null)
                .bootstrapSessionId(rs.getString("bootstrap_session_id")).hostKeySha256(rs.getString("host_key_sha256"))
                .createdAt(StorageTime.iso(rs.getObject("created_at", LocalDateTime.class)))
                .updatedAt(StorageTime.iso(rs.getObject("updated_at", LocalDateTime.class)))));
        enrichLinkedTargets(targets);
        return targets.stream().map(target -> target.fields().build()).toList();
    }

    private void enrichLinkedTargets(List<Target> targets) {
        var linked = targets.stream().filter(target -> target.agentId() != null)
                .collect(Collectors.groupingBy(Target::agentId));
        if (linked.isEmpty()) return;
        var ids = List.copyOf(linked.keySet());
        var named = new NamedParameterJdbcTemplate(jdbc);
        var mapper = BeanPropertyRowMapper.newInstance(Agent.class);
        for (int start = 0; start < ids.size(); start += AGENT_BATCH) {
            var batch = ids.subList(start, Math.min(start + AGENT_BATCH, ids.size()));
            var rows = named.query(AGENTS, Map.of("ids", batch), mapper);
            runtime.enrich(rows);
            for (var agent : rows) {
                for (var target : linked.getOrDefault(agent.getId(), List.of())) applyAgent(target.fields(), agent);
            }
        }
    }

    static void applyAgent(HostCredentialVO.HostCredentialVOBuilder builder, Agent agent) {
        if (CurrentHostMetrics.fresh(agent, StorageTime.now())) {
            builder.cpuUsage(CurrentHostMetrics.percent(agent.getCpuUsage()))
                    .memUsage(CurrentHostMetrics.percent(agent.getMemUsage()))
                    .diskUsage(CurrentHostMetrics.percent(agent.getDiskUsage()));
        }
        builder.agentId(agent.getId()).agentStatus(agent.getStatus())
                .hostname(agent.getHostname()).hostName(agent.getHostname())
                .os(agent.getOs()).arch(agent.getArch()).kernel(agent.getKernel())
                .cpuModel(agent.getCpuModel()).cpuCores(agent.getCpuCores()).memTotal(agent.getMemTotal())
                .agentVersion(agent.getAgentVersion())
                .lastHeartbeat(StorageTime.iso(agent.getLastHeartbeat()))
                .registeredAt(StorageTime.iso(agent.getRegisteredAt()))
                .authMode(agent.getAuthMode()).generation(agent.getGeneration())
                .lifecyclePending(agent.getLifecyclePending()).lifecycleState(agent.getLifecycleState())
                .runtime(agent.getRuntime());
    }
}
