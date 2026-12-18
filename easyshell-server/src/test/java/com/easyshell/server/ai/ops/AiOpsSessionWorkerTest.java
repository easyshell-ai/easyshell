package com.easyshell.server.ai.ops;

import com.easyshell.server.ai.model.dto.AiChatRequest;
import com.easyshell.server.ai.ops.AiOpsModels.Evidence;
import com.easyshell.server.ai.service.AiChatService;
import com.easyshell.server.ai.service.ChatModelFactory;
import com.easyshell.server.ai.service.stream.ChatRunRepository;
import com.easyshell.server.support.TemplateH2Database;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class AiOpsSessionWorkerTest {
    @Test
    @SuppressWarnings("unchecked")
    void initialSubscriptionMessageContainsOnlyTheTwoMeasurements() throws Exception {
        var data = new DriverManagerDataSource(TemplateH2Database.newUrl(), "sa", "");
        var jdbc = new JdbcTemplate(data);
        var mapper = new ObjectMapper().findAndRegisterModules().disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        var store = new AiOpsStore(jdbc, mapper);
        var plan = new AiOpsModels.PlanInput("plan", "Investigate utilization", "cluster", List.of("12"),
                List.of(), true, false, List.of(), null, null, List.of());
        jdbc.update("INSERT INTO ai_ops_plan(id,actor_id,version,name,definition_json,enabled) VALUES(1,71,1,'plan',?,TRUE)",
                store.json(plan));
        var time = LocalDateTime.of(2026, 1, 2, 3, 4, 5);
        jdbc.update("""
                INSERT INTO ai_ops_incident(id,plan_id,probe_id,probe_version,binding_version,actor_id,target,status,
                    session_id,trigger_json,latest_json,trend_json,started_at,updated_at,subscription_id)
                VALUES(41,1,23,2,1,71,'private-target','FIRING','event',?,?,'{}',NOW(6),NOW(6),17)
                """, store.json(sample(31, time, 91)), store.json(sample(32, time.plusMinutes(1), 96)));
        store.queue(store.plan(1, false), 41L, "event", OpsStartOrigin.incident());
        var contexts = mock(AiOpsIncidentContext.class);
        when(contexts.canStart(any(), any())).thenReturn(true);
        var chat = mock(AiChatService.class);
        ObjectProvider<AiChatService> provider = mock(ObjectProvider.class);
        when(provider.getObject()).thenReturn(chat);
        var worker = new AiOpsSessionWorker(store, mock(AiOpsTargets.class), contexts, mock(AiOpsChatSessions.class),
                new ChatRunRepository(jdbc), mock(ChatModelFactory.class), provider,
                new TransactionTemplate(new DataSourceTransactionManager(data)));

        worker.sweep();

        var request = ArgumentCaptor.forClass(AiChatRequest.class);
        verify(chat).startOperationsRun(request.capture(), eq(71L), eq("ai-ops"), any());
        String message = request.getValue().getMessage();
        assertThat(message).contains(plan.objective(), "readOpsIncident")
                .doesNotContain("private-target", "private-agent", "private-sample", "private-scope", "incidentId");
        assertThat(mapper.readTree(message.substring(message.indexOf('{')))).isEqualTo(mapper.readTree("""
                {"trigger":{"metric":"cpu_percent","value":91.0,"unit":"%","observedAt":"2026-01-02T03:04:05"},
                 "latest":{"metric":"cpu_percent","value":96.0,"unit":"%","observedAt":"2026-01-02T03:05:05"}}
                """));
    }

    private Evidence sample(long run, LocalDateTime time, double value) {
        var member = new Evidence.Member("private-agent", 7, "private-sample", time, value);
        return new Evidence(23, 2, run, "CLUSTER", "private-target", null, null, time, "cpu_percent", value, "%", "GT", 80,
                new Evidence.Passive("ANY", 12L, "private-scope", 1, 1, List.of(member)));
    }
}
