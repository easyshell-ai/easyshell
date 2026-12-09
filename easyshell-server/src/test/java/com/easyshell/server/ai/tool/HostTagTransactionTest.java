package com.easyshell.server.ai.tool;

import com.easyshell.server.model.entity.*;
import com.easyshell.server.repository.*;
import com.easyshell.server.service.HostAclService;
import com.easyshell.server.service.HostTagMemberships;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class HostTagTransactionTest {
    @Test void userBoundCopyRunsMembershipWriteInsideExplicitTransactionAndTagLock() {
        var agents=mock(AgentRepository.class);var tags=mock(TagRepository.class);
        var members=mock(AgentTagRepository.class);var acl=mock(HostAclService.class);var users=mock(UserRepository.class);
        var manager=mock(PlatformTransactionManager.class);var status=mock(TransactionStatus.class);
        when(manager.getTransaction(any())).thenReturn(status);
        var user=new User();user.setRole("admin");user.setStatus(1);
        when(users.findById(1L)).thenReturn(Optional.of(user));
        when(acl.canAccess(1L,"host")).thenReturn(true);
        var agent=new Agent();agent.setHostname("host");when(agents.findById("host")).thenReturn(Optional.of(agent));
        var writes = mock(HostTagMemberships.class);
        when(writes.currentGeneration("host")).thenReturn(OptionalLong.of(3));
        when(writes.addByName("host", 3, "tag", "#1890ff")).thenReturn(true);
        var tool=new HostTagTool(agents,tags,members,acl,users,writes);tool.setTransactions(manager);
        assertTrue(tool.forUser(1L,null).addTagToHost("host","tag").contains("添加"));
        var order = inOrder(manager, writes);
        order.verify(writes).currentGeneration("host");
        order.verify(manager).getTransaction(any());
        order.verify(writes).lockActiveHost("host", 3);
        order.verify(writes).addByName("host", 3, "tag", "#1890ff");
        order.verify(manager).commit(status);
    }
}
