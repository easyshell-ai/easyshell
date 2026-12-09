package com.easyshell.server.service;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.entity.Agent;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.repository.AgentRepository;
import com.easyshell.server.repository.MetricSnapshotRepository;
import com.easyshell.server.repository.UserRepository;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;

import java.util.Optional;
import java.util.OptionalLong;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class HostLifecycleServiceTest {
    private final AgentRepository agents = mock(AgentRepository.class);
    private final HostTagMemberships tags = mock(HostTagMemberships.class);
    private final MetricSnapshotRepository metrics = mock(MetricSnapshotRepository.class);
    private final HostIdentityService identities = mock(HostIdentityService.class);
    private final UserRepository users = mock(UserRepository.class);
    private final AuditLogService audit = mock(AuditLogService.class);
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);
    private final HostLifecycleService service = new HostLifecycleService(agents, metrics, identities, users,
            audit, jdbc, mock(ClusterMembershipService.class), mock(ClusterCustomFieldService.class), tags, transactions);

    @org.junit.jupiter.api.BeforeEach
    void transactions() {
        when(transactions.getTransaction(any())).thenReturn(mock(TransactionStatus.class));
    }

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
        when(identities.activeGeneration("a")).thenReturn(OptionalLong.of(4));
        when(identities.lock("a")).thenReturn(identity);
        Agent agent = new Agent();
        agent.setId("a");
        agent.setHostname("demo");
        agent.setIp("10.0.0.7");
        when(agents.findById("a")).thenReturn(Optional.of(agent));
        when(jdbc.queryForObject(any(String.class), eq(Number.class), eq("a"))).thenReturn(0L);
        doReturn(true).when(jdbc).execute(any(ConnectionCallback.class));

        service.removeHost("a", 1L, "AI");

        verify(jdbc).update("DELETE FROM agent_bound_key WHERE agent_id = ?", "a");
        verify(jdbc).update("DELETE FROM agent_key_challenge WHERE agent_id = ?", "a");
        verify(jdbc).update("DELETE FROM agent_enrollment_token WHERE agent_id = ?", "a");
        verify(jdbc).update("DELETE FROM agent_config_override WHERE agent_id = ?", "a");
        verify(jdbc).update("DELETE FROM agent_bootstrap_session WHERE agent_id = ?", "a");
        verify(jdbc).update("UPDATE agent SET runtime_json = NULL, runtime_updated_at = NULL WHERE id = ?", "a");
        verify(tags).deleteRetiredHostTags("a");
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
        verifyNoInteractions(agents, tags, metrics, identities, audit, jdbc);
    }
}
