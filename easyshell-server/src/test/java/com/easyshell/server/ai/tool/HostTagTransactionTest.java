package com.easyshell.server.ai.tool;

import com.easyshell.server.ai.context.ChatExecutionMode;
import com.easyshell.server.ai.orchestrator.OrchestrationRun;
import com.easyshell.server.ai.orchestrator.PlatformOperationConfirmationManager;
import com.easyshell.server.ai.orchestrator.PlatformOperationGate;
import com.easyshell.server.ai.orchestrator.ToolOutcome;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.easyshell.server.ai.tool.scope.ServerToolInvocation;
import com.easyshell.server.model.entity.*;
import com.easyshell.server.repository.*;
import com.easyshell.server.service.HostAclService;
import com.easyshell.server.service.HostTagMemberships;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class HostTagTransactionTest {
    @Test void userBoundCopyRunsMembershipWriteInsideExplicitTransactionAndTagLock() {
        var agents=mock(AgentRepository.class);
        var members=mock(AgentTagRepository.class);var acl=mock(HostAclService.class);var users=mock(UserRepository.class);
        var manager=mock(PlatformTransactionManager.class);var status=mock(TransactionStatus.class);
        when(manager.getTransaction(any())).thenReturn(status);
        when(status.isNewTransaction()).thenReturn(true);
        var user=new User();user.setRole("admin");user.setStatus(1);
        when(users.findById(1L)).thenReturn(Optional.of(user));
        when(acl.canAccess(1L,"host")).thenReturn(true);
        var agent=new Agent();agent.setHostname("host");when(agents.findById("host")).thenReturn(Optional.of(agent));
        var writes = mock(HostTagMemberships.class);
        when(writes.currentGeneration("host")).thenReturn(OptionalLong.of(3));
        when(writes.addByName("host", 3, "tag", "#1890ff")).thenReturn(true);
        var tool=new HostTagTool(agents,members,acl,users,writes);tool.setTransactions(manager);
        assertTrue(tool.forUser(1L,null).addTagToHost("host","tag").contains("添加"));
        var order = inOrder(manager, writes);
        order.verify(writes).currentGeneration("host");
        order.verify(manager).getTransaction(any());
        order.verify(writes).lockActiveHost("host", 3);
        order.verify(writes).addByName("host", 3, "tag", "#1890ff");
        order.verify(manager).commit(status);
    }

    @ParameterizedTest
    @CsvSource({"added, SUCCEEDED", "removed, SUCCEEDED", "unchanged, UNKNOWN", "stale, REJECTED",
            "revoked, REJECTED", "rollback, UNKNOWN", "joined, UNKNOWN", "lostAck, UNKNOWN"})
    void onlyAnAcknowledgedMembershipChangeProvesAWrite(String scenario, ToolOutcome.Status expected) {
        var agents = mock(AgentRepository.class);
        var acl = mock(HostAclService.class);
        var users = mock(UserRepository.class);
        var members = mock(HostTagMemberships.class);
        var manager = mock(PlatformTransactionManager.class);
        var status = mock(TransactionStatus.class);
        when(manager.getTransaction(any())).thenReturn(status);
        when(status.isNewTransaction()).thenReturn(!scenario.equals("joined"));
        when(status.isRollbackOnly()).thenReturn(scenario.equals("rollback"));
        if (scenario.equals("lostAck")) doThrow(new IllegalStateException("private SUCCEEDED")).when(manager).commit(status);
        var user = new User();
        user.setStatus(1);
        when(users.findById(1L)).thenReturn(Optional.of(user));
        when(acl.canAccess(1L, "host")).thenReturn(true, !scenario.equals("revoked"));
        var agent = new Agent();
        agent.setId("host");
        agent.setHostname("SUCCEEDED");
        when(agents.findById("host")).thenReturn(Optional.of(agent));
        when(members.currentGeneration("host")).thenReturn(OptionalLong.of(3));
        when(members.addByName("host", 3, "tag", "#1890ff")).thenReturn(!scenario.equals("unchanged"));
        when(members.removeByName("host", 3, "tag")).thenReturn(HostTagMemberships.Removal.REMOVED);
        var root = new HostTagTool(agents, mock(AgentTagRepository.class), acl, users, members);
        root.setTransactions(manager);
        var decisions = new PlatformOperationConfirmationManager();
        ReflectionTestUtils.setField(root, "gate", new PlatformOperationGate(decisions));
        var tool = root.forUser(1L, "ip");
        var run = new OrchestrationRun();
        run.bindExecutionMode(ChatExecutionMode.BUILD);
        run.bindSession("session", event -> assertTrue(decisions.decide(
                (String) event.getPlatformOperationData().get("operationId"), "session", 1L, true, "ip")));
        var context = new AiToolContext(1L, "ip", "session", new AiToolContext.Global());
        boolean remove = scenario.equals("removed");
        var result = run.call(() -> ServerToolInvocation.capture(run.newToolInvocationId(), context,
                remove ? "requestRemoveHostTag" : "requestAddSelectedHostTag", () -> remove
                        ? tool.requestRemoveHostTag("host", "tag")
                        : tool.requestAddHostTag("host", "tag", scenario.equals("stale") ? 2L : 3L)));
        assertNull(result.failure());
        assertFalse(result.value().contains("private"));
        assertEquals(expected, result.outcome().status());
        if (remove) verify(members).removeByName("host", 3, "tag");
        else verify(members, times(expected == ToolOutcome.Status.REJECTED ? 0 : 1)).addByName("host", 3, "tag", "#1890ff");
    }
}
