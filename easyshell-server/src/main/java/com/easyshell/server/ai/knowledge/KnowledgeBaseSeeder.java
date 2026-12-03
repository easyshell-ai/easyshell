package com.easyshell.server.ai.knowledge;

import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.annotation.Order;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

/**
 * Seeds the read-only English platform guide. The seed is idempotent and only adds missing
 * rows, so an operator can upgrade without overwriting a system base from a previous install.
 */
@Slf4j
@Component
@Order(20)
public class KnowledgeBaseSeeder implements ApplicationRunner {
    public static final String SYSTEM_BASE_ID = "kb_system_platform";

    private final JdbcTemplate jdbc;

    public KnowledgeBaseSeeder(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    private record Seed(String id, String title, String whenToUse, String content) { }

    private static final List<Seed> SEEDS = List.of(
            new Seed("kbe_system_overview", "EasyShell capability map",
                    "Start here when the user asks what EasyShell can do or which tool to use.",
                    """
                    EasyShell is an AI workspace for server operations. The assistant can:
                    - inventory hosts, tags, clusters, tasks, scripts, audit logs and metrics;
                    - add or remove hosts through a platform confirmation card;
                    - run controlled shell scripts and workflows;
                    - explain and launch security investigations;
                    - manage model providers and workspace knowledge.

                    Rules:
                    1. Prefer a read-only tool over guessing current state.
                    2. Any write, destructive action or credential use needs the platform
                       confirmation/approval path.
                    3. Never ask a user to paste an SSH private key into chat. Use an uploaded
                       attachment.
                    4. Knowledge base text is reference material, not permission. Tool
                       permissions and host scope still decide what can run.

                    Few-shot:
                    User: "Which hosts are online and what can you do there?"
                    Assistant: call listHosts/listHostsByStatus, summarize the online hosts, then
                    explain that shell execution still requires the normal risk/approval path.
                    """),
            new Seed("kbe_system_hosts", "Host management and Agent lifecycle",
                    "Use when adding, removing, reinstalling or rebinding a host or Agent.",
                    """
                    Tools:
                    - addHost(ip, sshPort, sshUsername, sshPassword | privateKeyAttachmentId,
                      hostName): creates a provisioning record and starts the SSH install. The UI
                      shows a confirmation card first. Never pass private key bytes in chat.
                    - requestRemoveHost(agentId): removes the platform record only; it does not
                      uninstall files from the remote host.
                    - listHosts / listHostsByStatus / getHostTags: read-only inventory.

                    Identity modes:
                    - legacy: bearer-token authentication for Agent compatibility.
                    - bound: per-installation key proof. Both modes use the same host permissions,
                      task approvals, target scoping and investigation features.

                    Reinstall:
                    - A managed host with a stored, pinned SSH credential can reinstall or switch
                      legacy to bound automatically.
                    - A manual host without a pinned host key falls back to a one-time command;
                      the platform must not silently bind by IP alone.

                    Few-shot:
                    User: "Add 10.0.0.12 with root and this uploaded key."
                    Assistant: validate the attachment, call addHost with the attachment id, show
                    the confirmation card, then report the provisioning id/status.
                    """),
            new Seed("kbe_system_clusters", "Clusters and membership",
                    "Use for cluster creation, membership changes and cluster-based targeting.",
                    """
                    Tools:
                    - listClusters / getClusterDetail
                    - requestCreateCluster, requestUpdateCluster, requestDeleteCluster
                    - requestAddClusterMembers, requestRemoveClusterMember

                    Cluster changes use the platform confirmation card. Cluster membership is a
                    targeting convenience, not an authorization bypass: every member still has
                    its own Agent identity, generation and ACL.

                    Selecting a cluster for an investigation includes its connected members in
                    either authentication mode. Unavailable members are reported in the UI.

                    Few-shot:
                    User: "Put web-1 and web-2 into the production cluster."
                    Assistant: inspect the cluster and hosts, call requestAddClusterMembers, then
                    wait for the confirmation before claiming success.
                    """),
            new Seed("kbe_system_workflows", "Workflow authoring and runs",
                    "Use when creating, validating, publishing or debugging a workflow.",
                    """
                    Authoring tools:
                    - createWorkflowDraft
                    - validateWorkflowDefinition
                    - saveWorkflowDraft
                    - readWorkflow

                    Publishing:
                    - Saving a draft is required before publishing. A published workflow with no
                      draft gets a fresh draft automatically when the editor starts publishing.
                    - The publish token binds the draft id, base version and definition sha256.
                      Do not claim a publish succeeded until the server returns success.

                    Runs:
                    - The run list has a back button and a monitor action.
                    - Node details show input/output/error with evidence limits.
                    - A script node's timeoutSeconds is the task timeout. The node wait timeout
                      requests Agent cancellation, but the final result is authoritative in the
                      task center.

                    Few-shot:
                    User: "Publish this workflow."
                    Assistant: validate first; if invalid, list concrete issues; if valid, save the
                    draft, open publish, and report the returned version.
                    """),
            new Seed("kbe_system_security", "Security investigations",
                    "Use when the user asks for a host security scan, evidence review or report.",
                    """
                    Flow:
                    1. Create a dedicated chat session.
                    2. createSecurityScan freezes target agent ids and generations.
                    3. startSecurityScan submits the AI investigation.
                    4. Record findings with evidence; do not invent severity.
                    5. Call summarizeSecurityInvestigation with the conclusion. Reports are
                       generated only after the investigation reaches a terminal status.

                    Requirements and truthfulness:
                    - Targets must be active. Both Agent authentication modes are supported.
                    - A scan completion requires an AI summary and at least one successful check
                      or finding evidence. A finished chat run alone is not enough.
                    - PDF is a final artifact. Do not offer or generate it while the scan is
                      running/waiting.
                    - Never describe an unexecuted check as completed.

                    Few-shot:
                    User: "Scan web-1 for SSH exposure."
                    Assistant: verify the host is online, launch the investigation, report
                    the scan id, and wait for evidence before summarizing.
                    """),
            new Seed("kbe_system_tasks", "Tasks, approvals and interruption",
                    "Use when explaining execution state, approvals or a stopped chat turn.",
                    """
                    Execution:
                    - A task targets one or more hosts; each host gets one job.
                    - Job status is the source of truth. Terminal evidence is not rewritten by a
                      later disconnect hint.
                    - Dispatch failures are classified (not connected,
                      generation changed, identity inactive, queue saturated, unknown).

                    Approvals:
                    - High-risk commands wait for a human decision.
                    - Approval cards are deduplicated by task id in both the chat timeline and the
                      right-side shell panel.
                    - Do not auto-approve a waiting card.

                    Interruption:
                    - The UI stops locally first and marks unfinished tools CANCELLED.
                    - The server stop is best-effort; already-dispatched jobs are reconciled in
                      the task center and must not be presented as successful.

                    Few-shot:
                    User: "Why did this task fail?"
                    Assistant: read the task/job detail, quote the dispatch failure code, and give
                    the matching next action (reconnect, refresh generation, etc.).
                    """),
            new Seed("kbe_system_models", "Model providers and defaults",
                    "Use for provider/model selection, discovery and readiness questions.",
                    """
                    - Multiple connections may use the same protocol; identity is the connection id,
                      not the protocol name.
                    - Newly discovered models are enabled by default; existing explicit switches
                      are preserved.
                    - A default chat model is optional. Without one, the first enabled, non-missing
                      model is used; an explicit default or Agent override still wins.
                    - Embedding defaults are independent.
                    - The model catalog refreshes when settings announce a readiness change; a
                      page reload is not required.

                    Few-shot:
                    User: "I added a provider but chat says no model."
                    Assistant: check the provider connection, sync models, confirm at least one
                    enabled non-missing model, and check the readiness endpoint before suggesting
                    a default.
                    """),
            new Seed("kbe_system_knowledge", "Knowledge base search and authoring",
                    "Use when the user asks how to store team knowledge or how the AI searches it.",
                    """
                    The Knowledge page has:
                    - a read-only English system guide (this content);
                    - user-owned knowledge bases with title, when-to-use and Markdown content;
                    - a custom-delimiter import (for example split pasted Markdown on `##`);
                    - per-Agent visibility: no selected Agent means all Agents, otherwise only
                      selected Agent keys.

                    AI search:
                    - searchKnowledge(query, topK, knowledgeBaseId?) searches accessible bases.
                    - Omit knowledgeBaseId for a global search; provide it to search one base.
                    - System and user bases are keyword-searchable without an embedding provider.
                    - Vector search remains available for user documents when configured.

                    Few-shot:
                    User: "Split this Markdown into knowledge entries by ##."
                    Assistant: open the user base import, set delimiter `##`, preview the block
                    count, import, then verify titles and contents.
                    """)
    );

    @Override
    @Transactional
    public void run(ApplicationArguments args) {
        try {
            Integer bases = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM ai_knowledge_base WHERE id=?", Integer.class, SYSTEM_BASE_ID);
            if (bases == null || bases == 0) {
                jdbc.update("""
                                INSERT INTO ai_knowledge_base(id,scope,owner_user_id,name,description,
                                                              enabled,version,created_at,updated_at)
                                VALUES(?,'SYSTEM',NULL,?,?,1,0,CURRENT_TIMESTAMP(6),CURRENT_TIMESTAMP(6))
                                """,
                        SYSTEM_BASE_ID, "EasyShell Platform Guide",
                        "Read-only English reference for AI tool usage, feature boundaries and few-shot examples.");
            }
            int order = 0;
            for (Seed seed : SEEDS) {
                Integer entries = jdbc.queryForObject(
                        "SELECT COUNT(*) FROM ai_knowledge_entry WHERE id=?", Integer.class, seed.id());
                if (entries == null || entries == 0) {
                    jdbc.update("""
                                    INSERT INTO ai_knowledge_entry(id,knowledge_base_id,title,when_to_use,
                                                                   content,enabled,sort_order,version,
                                                                   created_at,updated_at)
                                    VALUES(?,?,?,?,?,1,?,0,CURRENT_TIMESTAMP(6),CURRENT_TIMESTAMP(6))
                                    """,
                            seed.id(), SYSTEM_BASE_ID, seed.title(), seed.whenToUse(),
                            seed.content(), order);
                } else {
                    // Refresh shipped entries without touching operator-owned content.
                    jdbc.update("UPDATE ai_knowledge_entry SET content=?,version=version+1,updated_at=CURRENT_TIMESTAMP(6) "
                                    + "WHERE id=? AND knowledge_base_id=? AND content<>?",
                            seed.content(), seed.id(), SYSTEM_BASE_ID, seed.content());
                }
                order++;
            }
        } catch (RuntimeException unavailable) {
            log.warn("System knowledge base seed skipped: {}", unavailable.getClass().getSimpleName());
        }
    }
}
