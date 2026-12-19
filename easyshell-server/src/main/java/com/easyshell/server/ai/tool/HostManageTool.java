package com.easyshell.server.ai.tool;

import com.easyshell.server.ai.attachment.AttachmentService;
import com.easyshell.server.ai.orchestrator.OrchestrationRun;
import com.easyshell.server.ai.orchestrator.PlatformOperationGate;
import com.easyshell.server.ai.orchestrator.ToolOutcome;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.ai.tool.scope.ServerToolInvocation;
import com.easyshell.server.model.dto.HostProvisionRequest;
import com.easyshell.server.model.entity.Agent;
import com.easyshell.server.model.vo.HostCredentialVO;
import com.easyshell.server.repository.AgentRepository;
import com.easyshell.server.repository.UserRepository;
import com.easyshell.server.service.HostLifecycleService;
import com.easyshell.server.service.HostProvisionService;
import com.easyshell.server.service.HostUninstallService;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.function.Supplier;

@Component
public class HostManageTool {

    private final HostProvisionService hostProvisionService;
    private final UserRepository users;
    private final Long currentUserId;

    @Autowired(required = false) private PlatformOperationGate gate;
    @Autowired(required = false) private AttachmentService attachments;
    @Autowired(required = false) private HostLifecycleService hostLifecycle;
    @Autowired(required = false) private HostUninstallService hostUninstall;
    @Autowired(required = false) private AgentRepository agentRepository;
    @Autowired(required = false) private SensitiveDataFilter filter;

    @Autowired
    public HostManageTool(HostProvisionService hostProvisionService, UserRepository users) {
        this(hostProvisionService, users, null);
    }

    private HostManageTool(HostProvisionService hostProvisionService, UserRepository users, Long currentUserId) {
        this.hostProvisionService = hostProvisionService;
        this.users = users;
        this.currentUserId = currentUserId;
    }

    public HostManageTool forUser(Long userId, String sourceIp) {
        var bound = new HostManageTool(hostProvisionService, users, userId);
        bound.gate = gate;
        bound.attachments = attachments;
        bound.hostLifecycle = hostLifecycle;
        bound.hostUninstall = hostUninstall;
        bound.agentRepository = agentRepository;
        bound.filter = filter;
        return bound;
    }

    private boolean isActiveSuperAdmin() {
        if (currentUserId == null || currentUserId <= 0) return false;
        var user = users.findById(currentUserId).orElse(null);
        return user != null && Integer.valueOf(1).equals(user.getStatus());
    }

    private String blockedReason() {
        return gate == null ? "错误：平台操作确认不可用。"
                : gate.blockedReason(OrchestrationRun.current());
    }

    @Tool(description = "添加新主机到 EasyShell 并安装 Agent。认证方式二选一：提供 SSH 密码，"
            + "或让用户通过聊天附件上传私钥后传入 privateKeyAttachmentId。agentMode 可选 legacy 或 bound，"
            + "默认 legacy；bound 需要平台分配一次性 enrollment。绝不要让用户把私钥内容粘贴到对话中，"
            + "也不要把私钥内容作为参数传递。操作会先弹出平台操作确认卡，确认后才会连接目标主机。")
    public String addHost(
            @ToolParam(description = "目标主机 IP 地址") String ip,
            @ToolParam(description = "SSH 端口，默认 22") Integer sshPort,
            @ToolParam(description = "SSH 用户名") String sshUsername,
            @ToolParam(description = "SSH 密码；与 privateKeyAttachmentId 二选一", required = false) String sshPassword,
            @ToolParam(description = "用户上传的 SSH 私钥附件 ID；与密码二选一，不要传私钥内容", required = false) String privateKeyAttachmentId,
            @ToolParam(description = "主机显示名称", required = false) String hostName,
            @ToolParam(description = "Agent 身份模式：legacy 或 bound；默认 legacy", required = false) String agentMode) {
        try {
            if (!isActiveSuperAdmin()) return "错误：需要有效账号，操作已拒绝。";
            String blocked = blockedReason();
            if (blocked != null) return blocked;
            String mode = agentMode == null || agentMode.isBlank() ? "legacy" : agentMode.trim().toLowerCase();
            if (!java.util.Set.of("legacy", "bound").contains(mode)) return "错误：agentMode 只能是 legacy 或 bound。";
            boolean keyAuth = privateKeyAttachmentId != null && !privateKeyAttachmentId.isBlank();
            boolean passwordAuth = sshPassword != null && !sshPassword.isBlank();
            if (keyAuth == passwordAuth) return "错误：请提供 SSH 密码或已上传的私钥附件之一。";
            if (keyAuth && attachments == null) return "错误：附件服务不可用。";
            String address = ip == null ? "" : ip.trim();
            String username = sshUsername == null ? "" : sshUsername.trim();
            if (address.isEmpty() || username.isEmpty()) return "错误：请提供目标主机地址和 SSH 用户名。";
            int port = sshPort == null ? 22 : sshPort;

            String attachmentName = null;
            if (keyAuth) {
                // Validate the uploaded key before showing the card; the raw value is not retained here.
                attachmentName = attachments.readSshPrivateKey(privateKeyAttachmentId,
                        OrchestrationRun.current().sessionId(), currentUserId).name();
            }

            var intent = new LinkedHashMap<String, Object>();
            intent.put("action", "ADD_HOST");
            intent.put("ip", address);
            intent.put("sshPort", port);
            intent.put("sshUsername", username);
            intent.put("authType", keyAuth ? "key" : "password");
            intent.put("agentMode", mode);
            if (hostName != null && !hostName.isBlank()) intent.put("hostName", hostName.trim());
            if (keyAuth) {
                intent.put("attachmentId", privateKeyAttachmentId);
                intent.put("attachmentName", attachmentName);
            }
            var display = new LinkedHashMap<String, Object>();
            display.put("authMethod", keyAuth ? "key" : "password");
            display.put("agentMode", mode);
            String target = username + "@" + address + ":" + port;
            String result = gate.request(OrchestrationRun.current(), currentUserId, intent,
                    target, display,
                    () -> addHostNow(address, port, username, passwordAuth ? sshPassword : null,
                            keyAuth ? privateKeyAttachmentId : null, hostName, mode));
            return result;
        } catch (Exception e) {
            return "添加主机失败: " + safeMessage(e);
        }
    }

    /** Test/compatibility overload; the model sees the annotated method above. */
    String addHost(String ip, Integer sshPort, String sshUsername, String sshPassword,
                   String privateKeyAttachmentId, String hostName) {
        return addHost(ip, sshPort, sshUsername, sshPassword, privateKeyAttachmentId, hostName, "legacy");
    }

    /** Test/compatibility overload; the model sees the annotated two-argument method. */
    public String requestRemoveHost(String agentId) {
        return requestRemoveHost(agentId, false);
    }

    /** Legacy internal entry point for focused tests; the model only sees the confirmed tool above. */
    String addHost(String ip, Integer sshPort, String sshUsername, String sshPassword) {
        if (!isActiveSuperAdmin()) return "错误：需要有效账号，操作已拒绝。";
        return addHostNow(ip, sshPort == null ? 22 : sshPort, sshUsername, sshPassword, null, null, "legacy");
    }

    private String addHostNow(String ip, int sshPort, String sshUsername, String sshPassword,
                              String privateKeyAttachmentId, String hostName, String agentMode) {
        HostProvisionRequest request = new HostProvisionRequest();
        request.setIp(ip);
        request.setSshPort(sshPort);
        request.setSshUsername(sshUsername);
        request.setHostName(hostName == null || hostName.isBlank() ? null : hostName.trim());
        request.setDeployNow(true);
        request.setAuthMode(agentMode);

        String keyAttachment = null;
        if (privateKeyAttachmentId != null && !privateKeyAttachmentId.isBlank()) {
            var key = attachments.readSshPrivateKey(privateKeyAttachmentId,
                    OrchestrationRun.current().sessionId(), currentUserId);
            request.setAuthType("key");
            request.setSshPrivateKey(key.content());
            keyAttachment = privateKeyAttachmentId;
        } else {
            request.setAuthType("password");
            request.setSshPassword(sshPassword);
        }

        HostCredentialVO vo = asActor(() -> hostProvisionService.saveAndMaybeDeploy(request));
        if (keyAttachment != null) attachments.consumeSshPrivateKey(keyAttachment, currentUserId);
        String title = vo.getQueueErrorCode() != null ? "已保存主机连接，部署未受理。"
                : vo.getLatestAttemptId() == null ? "已保存主机连接，尚未确认部署任务。" : "已提交主机部署任务。";
        return String.format("%s\n" +
                "- 目标IP: %s\n" +
                "- SSH端口: %d\n" +
                "- 认证方式: %s\n" +
                "- Agent 模式: %s\n" +
                "- 部署记录ID: %d\n" +
                "- 尝试ID: %s\n" +
                "- 当前状态: %s\n" +
                (vo.getQueueErrorCode() == null ? "" : "- 入队失败: " + vo.getQueueErrorCode() + "\n") +
                "用 getHostProvisionStatus 查询实际进度。若确认目标已有安装，需经用户明确同意后才能接管。",
                title, vo.getIp(), vo.getSshPort(), "key".equals(request.getAuthType()) ? "SSH 私钥" : "SSH 密码",
                agentMode, vo.getId(), vo.getLatestAttemptId() == null ? "—" : vo.getLatestAttemptId(),
                vo.getProvisionStatus())
                + (keyAttachment == null ? "" : "\n上传的私钥附件已从附件存储中清除。");
    }

    @Tool(description = "请求从平台移除主机和 Agent 记录。uninstallAgent=true 时会先尝试通过可信托管 SSH "
            + "卸载远端 Agent，再删除平台记录；没有托管安装时只返回手动卸载命令，不会伪装成功。"
            + "先生成平台操作确认卡，当前用户确认后才会执行。")
    public String requestRemoveHost(
            @ToolParam(description = "目标主机的 Agent ID。如果上下文中用户已指定目标主机则直接使用其 ID，否则请先调用 listHosts 工具获取") String agentId,
            @ToolParam(description = "是否同时卸载远端 Agent；仅可信托管 SSH 安装支持自动卸载", required = false) Boolean uninstallAgent) {
        try {
            if (!isActiveSuperAdmin()) return "错误：需要有效账号，操作已拒绝。";
            String blocked = blockedReason();
            if (blocked != null) return blocked;
            if (hostLifecycle == null || agentRepository == null) return "错误：主机移除服务不可用。";
            Agent agent = agentRepository.findById(agentId).orElse(null);
            if (agent == null) return "主机不存在: " + agentId;
            var intent = new LinkedHashMap<String, Object>();
            intent.put("action", "REMOVE_HOST");
            intent.put("agentId", agentId);
            intent.put("hostname", agent.getHostname());
            intent.put("ip", agent.getIp());
            intent.put("uninstallAgent", Boolean.TRUE.equals(uninstallAgent));
            var display = new LinkedHashMap<String, Object>();
            display.put("detail", Boolean.TRUE.equals(uninstallAgent) ? "managed-uninstall" : "platform-record-only");
            String target = (agent.getHostname() == null ? agentId : agent.getHostname())
                    + (agent.getIp() == null ? "" : " (" + agent.getIp() + ")");
            return gate.request(OrchestrationRun.current(), currentUserId, intent,
                    target, display, () -> removeHostNow(agentId, Boolean.TRUE.equals(uninstallAgent)));
        } catch (Exception e) {
            return "移除主机失败: " + safeMessage(e);
        }
    }

    String removeHostNow(String agentId) {
        return removeHostNow(agentId, false);
    }

    String removeHostNow(String agentId, boolean uninstallAgent) {
        if (!isActiveSuperAdmin()) return "错误：需要有效账号，操作已拒绝。";
        if (!uninstallAgent) {
            if (hostLifecycle == null) return "错误：主机移除服务不可用。";
            Agent removed = hostLifecycle.removeHost(agentId, currentUserId, "AI");
            return "已从平台移除主机「" + removed.getHostname() + "」(" + removed.getIp()
                    + ")。远端 Agent 文件未卸载。";
        }
        if (hostUninstall == null) return "错误：远端卸载服务不可用。";
        var info = hostUninstall.info(agentId);
        if (!info.managed()) {
            return "该主机没有可信托管 SSH 安装，不能自动卸载。请在主机上执行以下命令后，再仅移除平台记录：\n"
                    + (info.command() == null ? "（无法生成卸载命令）" : info.command());
        }
        try {
            // HostUninstallService prepares the confirmation from the SecurityContext, so
            // the AI entry point must expose the same actor identity as add/takeover.
            var ticket = asActor(() -> hostUninstall.requestUninstall(agentId, currentUserId, "AI", false));
            if (ticket == null || ticket.attemptId() == null || ticket.attemptId().isBlank()
                    || ticket.credentialId() == null || ticket.credentialId() <= 0) return "HOST_UNINSTALL_UNCERTAIN";
            var invocation = ServerToolInvocation.current();
            if (invocation != null && "requestRemoveHost".equals(invocation.toolName())
                    && !TransactionSynchronizationManager.isActualTransactionActive()) {
                ServerToolInvocation.report(ToolOutcome.Status.ACCEPTED, "HOST_UNINSTALL_QUEUED");
            }
            return "已提交远端卸载任务。\n- 任务ID: " + ticket.attemptId()
                    + "\n- 部署记录ID: " + ticket.credentialId()
                    + "\n[查看卸载进度](/host?credentialId=" + ticket.credentialId() + "&attemptId=" + ticket.attemptId() + ")"
                    + "\n远端卸载和平台归档分别确认。";
        } catch (Exception failure) {
            return "HOST_UNINSTALL_UNCERTAIN";
        }
    }

    @Tool(description = "查询主机部署记录的状态，包括当前阶段、最新尝试摘要、关联 Agent 和版本。"
            + "addHost 返回部署记录 ID 后，用它确认安装进度；遇到已有安装时也用它确认是否需要 takeoverHost。")
    public String getHostProvisionStatus(
            @ToolParam(description = "部署记录 ID，即 addHost 返回的部署记录ID") Long credentialId) {
        try {
            if (!isActiveSuperAdmin()) return "错误：需要有效账号，操作已拒绝。";
            if (credentialId == null || credentialId <= 0) return "错误：请提供有效的部署记录 ID。";
            HostCredentialVO vo = asActor(() -> hostProvisionService.getById(credentialId));
            return String.format("部署记录 %d\n- 目标: %s@%s:%d\n- 状态: %s\n- 最新尝试: %s\n- 摘要: %s\n"
                            + "- 关联 Agent: %s\n- Agent 版本: %s\n- Agent 状态: %s\n- 归档: %s",
                    vo.getId(), vo.getSshUsername(), vo.getIp(), vo.getSshPort() == null ? 22 : vo.getSshPort(),
                    vo.getProvisionStatus(), vo.getLatestAttemptId(), vo.getAttemptSummary(),
                    vo.getAgentId() == null ? "无" : vo.getAgentId(),
                    vo.getAgentVersion() == null ? "未知" : vo.getAgentVersion(),
                    vo.getAgentStatus() == null ? "未知" : vo.getAgentStatus(),
                    Boolean.TRUE.equals(vo.getArchived()) ? "是" : "否");
        } catch (Exception e) {
            return "查询部署状态失败: " + safeMessage(e);
        }
    }

    @Tool(description = "接管目标主机上已有的 EasyShell 安装。会先停止旧 Agent，把旧文件移入服务端备份，"
            + "再按该部署记录的 legacy/bound 模式重新安装。仅在 addHost 返回已有安装、且用户明确确认接管时使用；"
            + "会先弹出平台操作确认卡。")
    public String takeoverHost(
            @ToolParam(description = "部署记录 ID，即 addHost 返回的部署记录ID") Long credentialId,
            @ToolParam(description = "确认目标 IP，必须与部署记录完全一致") String confirmIp) {
        try {
            if (!isActiveSuperAdmin()) return "错误：需要有效账号，操作已拒绝。";
            String blocked = blockedReason();
            if (blocked != null) return blocked;
            if (credentialId == null || credentialId <= 0) return "错误：请提供有效的部署记录 ID。";
            if (confirmIp == null || confirmIp.isBlank()) return "错误：请提供确认目标 IP。";
            HostCredentialVO vo = asActor(() -> hostProvisionService.getById(credentialId));
            if (!vo.getIp().equalsIgnoreCase(confirmIp.trim())) {
                return "错误：确认 IP 与部署记录不一致。";
            }
            var intent = new LinkedHashMap<String, Object>();
            intent.put("action", "TAKEOVER_HOST");
            intent.put("credentialId", credentialId);
            intent.put("ip", vo.getIp());
            intent.put("sshPort", vo.getSshPort());
            intent.put("sshUsername", vo.getSshUsername());
            intent.put("agentMode", vo.getBootstrapSessionId() == null ? "legacy" : "bound");
            var display = new LinkedHashMap<String, Object>();
            display.put("detail", "replace-existing-installation");
            String target = vo.getSshUsername() + "@" + vo.getIp() + ":" + vo.getSshPort();
            return gate.request(OrchestrationRun.current(), currentUserId, intent,
                    target, display, () -> takeoverNow(credentialId, confirmIp));
        } catch (Exception e) {
            return "接管主机失败: " + safeMessage(e);
        }
    }

    private String takeoverNow(Long credentialId, String confirmIp) {
        if (!isActiveSuperAdmin()) return "错误：需要有效账号，操作已拒绝。";
        var vo = asActor(() -> hostProvisionService.takeover(credentialId, confirmIp));
        return String.format("已提交接管任务。\n- 目标: %s@%s:%d\n- 部署记录ID: %d\n- 当前状态: %s\n"
                        + "旧 Agent 会被停止并移入服务端备份，新 Agent 正在后台安装。",
                vo.getSshUsername(), vo.getIp(), vo.getSshPort() == null ? 22 : vo.getSshPort(),
                vo.getId(), vo.getProvisionStatus());
    }

    private <T> T asActor(Supplier<T> action) {
        var context = SecurityContextHolder.getContext();
        var previous = context.getAuthentication();
        try {
            context.setAuthentication(UsernamePasswordAuthenticationToken.authenticated(
                    currentUserId, null, List.of()));
            return action.get();
        } finally {
            context.setAuthentication(previous);
        }
    }

    private String safeMessage(Exception error) {
        String message = error.getMessage() == null ? "未知错误" : error.getMessage();
        return filter == null ? message : filter.filter(message);
    }
}
