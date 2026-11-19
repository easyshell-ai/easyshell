package com.easyshell.server.ai.tool;

import com.easyshell.server.ai.attachment.AttachmentService;
import com.easyshell.server.ai.orchestrator.OrchestrationRun;
import com.easyshell.server.ai.orchestrator.PlatformOperationGate;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.model.dto.HostProvisionRequest;
import com.easyshell.server.model.entity.Agent;
import com.easyshell.server.model.vo.HostCredentialVO;
import com.easyshell.server.repository.AgentRepository;
import com.easyshell.server.repository.UserRepository;
import com.easyshell.server.service.HostLifecycleService;
import com.easyshell.server.service.HostProvisionService;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;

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
            + "或让用户通过聊天附件上传私钥后传入 privateKeyAttachmentId。绝不要让用户把私钥内容粘贴到对话中，"
            + "也不要把私钥内容作为参数传递。操作会先弹出平台操作确认卡，确认后才会连接目标主机。")
    public String addHost(
            @ToolParam(description = "目标主机 IP 地址") String ip,
            @ToolParam(description = "SSH 端口，默认 22") Integer sshPort,
            @ToolParam(description = "SSH 用户名") String sshUsername,
            @ToolParam(description = "SSH 密码；与 privateKeyAttachmentId 二选一", required = false) String sshPassword,
            @ToolParam(description = "用户上传的 SSH 私钥附件 ID；与密码二选一，不要传私钥内容", required = false) String privateKeyAttachmentId,
            @ToolParam(description = "主机显示名称", required = false) String hostName) {
        try {
            if (!isActiveSuperAdmin()) return "错误：需要有效账号，操作已拒绝。";
            String blocked = blockedReason();
            if (blocked != null) return blocked;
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
            if (hostName != null && !hostName.isBlank()) intent.put("hostName", hostName.trim());
            if (keyAuth) {
                intent.put("attachmentId", privateKeyAttachmentId);
                intent.put("attachmentName", attachmentName);
            }
            var display = new LinkedHashMap<String, Object>();
            display.put("authMethod", keyAuth ? "key" : "password");
            String target = username + "@" + address + ":" + port;
            String result = gate.request(OrchestrationRun.current(), currentUserId, intent,
                    "添加主机", "将通过 SSH 连接目标主机并安装 Agent。请核对地址和认证方式。",
                    target, display,
                    () -> addHostNow(address, port, username, passwordAuth ? sshPassword : null,
                            keyAuth ? privateKeyAttachmentId : null, hostName));
            return result;
        } catch (Exception e) {
            return "添加主机失败: " + safeMessage(e);
        }
    }

    /** Legacy internal entry point for focused tests; the model only sees the confirmed tool above. */
    String addHost(String ip, Integer sshPort, String sshUsername, String sshPassword) {
        if (!isActiveSuperAdmin()) return "错误：需要有效账号，操作已拒绝。";
        return addHostNow(ip, sshPort == null ? 22 : sshPort, sshUsername, sshPassword, null, null);
    }

    private String addHostNow(String ip, int sshPort, String sshUsername, String sshPassword,
                              String privateKeyAttachmentId, String hostName) {
        HostProvisionRequest request = new HostProvisionRequest();
        request.setIp(ip);
        request.setSshPort(sshPort);
        request.setSshUsername(sshUsername);
        request.setHostName(hostName == null || hostName.isBlank() ? null : hostName.trim());
        request.setDeployNow(true);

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

        HostCredentialVO vo = asActor(() -> {
            HostCredentialVO saved = hostProvisionService.provision(request);
            hostProvisionService.startProvisionAsync(saved.getId());
            return saved;
        });
        if (keyAttachment != null) attachments.consumeSshPrivateKey(keyAttachment, currentUserId);
        return String.format("已提交主机部署任务。\n" +
                "- 目标IP: %s\n" +
                "- SSH端口: %d\n" +
                "- 认证方式: %s\n" +
                "- 部署记录ID: %d\n" +
                "- 当前状态: %s\n" +
                "Agent 正在后台安装中，通常需要 1-2 分钟完成。安装成功后主机会自动注册到平台。",
                vo.getIp(), vo.getSshPort(), "key".equals(request.getAuthType()) ? "SSH 私钥" : "SSH 密码",
                vo.getId(), vo.getProvisionStatus())
                + (keyAttachment == null ? "" : "\n上传的私钥附件已从附件存储中清除。");
    }

    @Tool(description = "请求从平台移除主机和 Agent 记录。会清除主机标签和监控数据；"
            + "不会远程卸载 Agent 文件。先生成平台操作确认卡，当前用户确认后才会执行。")
    public String requestRemoveHost(
            @ToolParam(description = "目标主机的 Agent ID。如果上下文中用户已指定目标主机则直接使用其 ID，否则请先调用 listHosts 工具获取") String agentId) {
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
            var display = new LinkedHashMap<String, Object>();
            display.put("detail", "platform-record-only");
            String target = (agent.getHostname() == null ? agentId : agent.getHostname())
                    + (agent.getIp() == null ? "" : " (" + agent.getIp() + ")");
            return gate.request(OrchestrationRun.current(), currentUserId, intent,
                    "移除主机", "将从平台移除主机和 Agent 记录，并清除标签与监控数据；不会远程卸载 Agent 文件。",
                    target, display, () -> removeHostNow(agentId));
        } catch (Exception e) {
            return "移除主机失败: " + safeMessage(e);
        }
    }

    String removeHostNow(String agentId) {
        if (!isActiveSuperAdmin()) return "错误：需要有效账号，操作已拒绝。";
        if (hostLifecycle == null) return "错误：主机移除服务不可用。";
        Agent removed = hostLifecycle.removeHost(agentId, currentUserId, "AI");
        return "已从平台移除主机「" + removed.getHostname() + "」(" + removed.getIp()
                + ")。远端 Agent 文件未卸载。";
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
