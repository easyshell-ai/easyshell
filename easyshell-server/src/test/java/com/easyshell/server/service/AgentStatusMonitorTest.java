package com.easyshell.server.service;

import com.easyshell.server.common.time.StorageTime;
import com.easyshell.server.repository.AgentRepository;
import com.easyshell.server.repository.AgentRepository.HeartbeatStatus;
import com.easyshell.server.repository.MetricSnapshotRepository;
import com.easyshell.server.websocket.AgentWebSocketHandler;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class AgentStatusMonitorTest {
    private final AgentRepository agents = mock(AgentRepository.class);
    private final MetricSnapshotRepository metrics = mock(MetricSnapshotRepository.class);
    private final HostIdentityService identities = mock(HostIdentityService.class);
    private final AgentWebSocketHandler sockets = mock(AgentWebSocketHandler.class);
    private final TransactionTemplate transactions = mock(TransactionTemplate.class);
    private final AgentStatusMonitor monitor = new AgentStatusMonitor(agents,
            metrics, mock(TaskService.class), sockets, identities, transactions, new ObjectMapper());
    private static final Instant START = Instant.parse("2026-01-02T03:04:05Z");

    @BeforeEach
    void setup() {
        when(identities.lockExisting("a")).thenReturn(new HostIdentityService.Identity("a", 3, true));
        doAnswer(invocation -> {
            Consumer<TransactionStatus> callback = invocation.getArgument(0);
            callback.accept(mock(TransactionStatus.class));
            return null;
        }).when(transactions).executeWithoutResult(any());
    }

    @Test
    void staleScannedAgentDoesNotOverwriteRecreatedHost() {
        scan(agent(1, Instant.now().minusSeconds(300)));
        when(identities.lockExisting("a")).thenReturn(new HostIdentityService.Identity("a", 4, true));
        monitor.checkAgentStatus();
        verify(identities).lockExisting("a");
        verify(agents, never()).findHeartbeatStatus(any());
        verify(agents, never()).changeHeartbeatStatus(any(), anyInt(), anyInt(), any());
    }

    @Test
    void deletedAgentIsNotRecreated() {
        scan(agent(1, Instant.now().minusSeconds(300)));
        when(agents.findHeartbeatStatus("a")).thenReturn(Optional.empty());
        monitor.checkAgentStatus();
        verify(agents, never()).changeHeartbeatStatus(any(), anyInt(), anyInt(), any());
    }

    @Test
    void heartbeatAndConfigAreReadAgainAfterLock() {
        Instant heartbeat = Instant.now().minusSeconds(110);
        var current = agent(1, heartbeat);
        var fresh = agent(1, Instant.now());
        var changed = agent(1, heartbeat);
        when(changed.getOverrideJson()).thenReturn("{\"heartbeatInterval\":120}");
        when(changed.getPreviousRuntime()).thenReturn(runtime(120));
        scan(current);
        when(agents.findHeartbeatStatus("a")).thenReturn(Optional.of(fresh)).thenReturn(Optional.of(changed));
        monitor.checkAgentStatus();
        monitor.checkAgentStatus();
        verify(agents, times(2)).findHeartbeatStatus("a");
        verify(agents, never()).changeHeartbeatStatus(any(), anyInt(), anyInt(), any());
    }

    @Test
    void absoluteHeartbeatTakesPrecedenceOverAmbiguousWallTimeUnderLock() {
        var current = agent(1, Instant.now().minusSeconds(100));
        when(current.getHeartbeatTime()).thenReturn(StorageTime.now().plusHours(1));
        scan(current);
        when(agents.findHeartbeatStatus("a")).thenReturn(Optional.of(current));
        monitor.checkAgentStatus();
        var order = inOrder(identities, agents);
        order.verify(identities).lockExisting("a");
        order.verify(agents).findHeartbeatStatus("a");
        order.verify(agents).changeHeartbeatStatus(eq("a"), eq(1), eq(0), any());
    }

    @ParameterizedTest
    @ValueSource(ints = {30, 60, 120, 3600})
    void transitionsAfterTwoAndThreePeriods(int period) {
        var current = agent(1, START);
        when(current.getGlobalInterval()).thenReturn(String.valueOf(period));
        when(current.getPreviousRuntime()).thenReturn(runtime(period));
        assertThat(monitor.nextStatus(current, START.plusSeconds(period + 1))).isOne();
        assertThat(monitor.nextStatus(current, START.plusSeconds(2L * period).minusMillis(1))).isOne();
        assertThat(monitor.nextStatus(current, START.plusSeconds(2L * period))).isEqualTo(2);
        when(current.getStatus()).thenReturn(2);
        assertThat(monitor.nextStatus(current, START.plusSeconds(3L * period).minusMillis(1))).isEqualTo(2);
        assertThat(monitor.nextStatus(current, START.plusSeconds(3L * period))).isZero();
    }

    @Test
    void onlyNewHeartbeatsCanRestoreOnlineWhenControlChannelRemainsOpen() {
        var current = agent(1, Instant.now().minusSeconds(300));
        when(sockets.isAgentConnected("a", 3)).thenReturn(true);
        assertThat(monitor.nextStatus(current, Instant.now())).isEqualTo(2);
        when(current.getStatus()).thenReturn(2);
        scan(current);
        monitor.checkAgentStatus();
        verifyNoInteractions(identities, transactions);
        when(current.getHeartbeatEpochMs()).thenReturn(null);
        assertThat(monitor.nextStatus(current, Instant.now())).isEqualTo(2);
        when(sockets.isAgentConnected("a", 3)).thenReturn(false);
        assertThat(monitor.nextStatus(current, Instant.now())).isZero();
    }

    @Test
    void changingOverrideInBothDirectionsDoesNotFlapOrLetOldTimersHideOutages() {
        var current = agent(1, START);
        when(current.getGlobalInterval()).thenReturn("60");
        when(current.getOverrideJson()).thenReturn("{\"heartbeatInterval\":120}");
        when(current.getOverrideChangedAt()).thenReturn(StorageTime.encode(START.plusSeconds(25)));
        assertThat(monitor.nextStatus(current, START.plusSeconds(90))).isZero();
        when(current.getPreviousRuntime()).thenReturn(runtime(30));
        assertThat(monitor.nextStatus(current, START.plusSeconds(90))).isZero();
        when(current.getPreviousRuntime()).thenReturn(runtime(120));
        assertThat(monitor.nextStatus(current, START.plusSeconds(145))).isOne();

        when(current.getOverrideJson()).thenReturn("{\"heartbeatInterval\":30}");
        when(current.getOverrideChangedAt()).thenReturn(StorageTime.encode(START.plusSeconds(110)));
        when(current.getPreviousRuntime()).thenReturn(runtime(120));
        assertThat(monitor.nextStatus(current, START.plusSeconds(150))).isOne();
        assertThat(monitor.nextStatus(current, START.plusSeconds(170))).isEqualTo(2);
        assertThat(monitor.nextStatus(current, START.plusSeconds(200))).isZero();

        when(current.getHeartbeatEpochMs()).thenReturn(START.plusSeconds(145).toEpochMilli());
        assertThat(monitor.nextStatus(current, START.plusSeconds(205))).isEqualTo(2);
        assertThat(monitor.nextStatus(current, START.plusSeconds(235))).isZero();
    }

    @ParameterizedTest
    @ValueSource(strings = {"{}", "null", "{", "{\"heartbeatInterval\":120}", "{\"heartbeatInterval\":86400}"})
    void invalidReportsCannotExtendTheLegacyTimeout(String report) {
        var current = agent(1, START);
        when(current.getHeartbeatEpochMs()).thenReturn(null);
        when(current.getHeartbeatTime()).thenReturn(StorageTime.encode(START));
        when(current.getGlobalInterval()).thenReturn("86400");
        when(current.getGlobalChangedAt()).thenReturn(StorageTime.encode(START.plusSeconds(80)));
        when(current.getOverrideJson()).thenReturn("{\"heartbeatInterval\":3601}");
        when(current.getPreviousRuntime()).thenReturn(report);
        assertThat(monitor.nextStatus(current, START.plusSeconds(60))).isEqualTo(2);
        assertThat(monitor.nextStatus(current, START.plusSeconds(90))).isZero();
    }

    @Test
    void oldMetricsAreDeletedInBatches() {
        when(metrics.deleteBatchBefore(any(), eq(5000))).thenReturn(5000, 5000, 2000);
        monitor.cleanupOldMetrics();
        verify(metrics, times(3)).deleteBatchBefore(any(), eq(5000));
    }

    private void scan(HeartbeatStatus agent) {
        when(agents.findStatusCandidates(anyLong(), any())).thenReturn(List.of(agent));
    }

    static String runtime(int period) {
        String hash = AgentConfigService.hash(Map.of(AgentConfigService.KEY_HEARTBEAT, String.valueOf(period),
                AgentConfigService.KEY_LOG_LEVEL, "info"));
        return "{\"heartbeatInterval\":" + period + ",\"logLevel\":\"info\",\"configHash\":\"" + hash + "\"}";
    }

    private HeartbeatStatus agent(int status, Instant heartbeat) {
        var agent = mock(HeartbeatStatus.class);
        when(agent.getId()).thenReturn("a");
        when(agent.getGeneration()).thenReturn(3L);
        when(agent.getStatus()).thenReturn(status);
        when(agent.getHeartbeatEpochMs()).thenReturn(heartbeat.toEpochMilli());
        return agent;
    }
}
