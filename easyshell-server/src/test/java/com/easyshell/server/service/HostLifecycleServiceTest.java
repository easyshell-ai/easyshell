package com.easyshell.server.service;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.entity.Agent;
import com.easyshell.server.model.entity.AgentTag;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.repository.AgentRepository;
import com.easyshell.server.repository.AgentTagRepository;
import com.easyshell.server.repository.MetricSnapshotRepository;
import com.easyshell.server.repository.UserRepository;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class HostLifecycleServiceTest {
    private final AgentRepository agents = mock(AgentRepository.class);
    private final AgentTagRepository tags = mock(AgentTagRepository.class);
    private final MetricSnapshotRepository metrics = mock(MetricSnapshotRepository.class);
    private final HostIdentityService identities = mock(HostIdentityService.class);
    private final UserRepository users = mock(UserRepository.class);
    private final AuditLogService audit = mock(AuditLogService.class);
    private final HostLifecycleService service = new HostLifecycleService(agents, tags, metrics, identities, users, audit);

    private static User user(int status) {
        User user = new User();
        user.setUsername("operator");
        user.setStatus(status);
        return user;
    }

    @Test
    void retiresTheAgentAndClearsPlatformRelationsInOneOperation() {
        User active = user(1);
        when(users.findById(1L)).thenReturn(Optional.of(active));
        var identity = new HostIdentityService.Identity("a", 4, true);
        when(identities.lock("a")).thenReturn(identity);
        Agent agent = new Agent();
        agent.setId("a");
        agent.setHostname("demo");
        agent.setIp("10.0.0.7");
        when(agents.findById("a")).thenReturn(Optional.of(agent));
        AgentTag tag = new AgentTag();
        tag.setAgentId("a");
        tag.setTagId(3L);
        when(tags.findByAgentId("a")).thenReturn(List.of(tag));

        service.removeHost("a", 1L, "AI");

        verify(tags).delete(tag);
        verify(metrics).deleteByAgentId("a");
        verify(agents).deleteById("a");
        verify(identities).retire(identity);
        verify(audit).logSync(1L, "AI", "DELETE_HOST", "agent", "a", "Host record retired", null, "success");
    }

    @Test
    void disabledOrMissingActorsCannotRetireAHost() {
        when(users.findById(1L)).thenReturn(Optional.of(user(0)));
        assertThatThrownBy(() -> service.removeHost("a", 1L, "AI"))
                .isInstanceOf(BusinessException.class)
                .extracting("code").isEqualTo(403);
        when(users.findById(2L)).thenReturn(Optional.empty());
        assertThatThrownBy(() -> service.removeHost("a", 2L, "AI"))
                .isInstanceOf(BusinessException.class)
                .extracting("code").isEqualTo(403);
        verifyNoInteractions(agents, tags, metrics, identities, audit);
    }
}
