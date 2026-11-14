package com.easyshell.server.ai.team.execution;

import com.easyshell.server.model.entity.User;
import com.easyshell.server.security.LiteUserAccess;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import java.util.List;
import static com.easyshell.server.ai.team.entity.TeamTypes.*;
import static com.easyshell.server.ai.team.execution.TeamExecutionCommands.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class TeamExecutionControllerTest {
    private final TeamExecutionQueries queries = mock(TeamExecutionQueries.class);
    private final LiteUserAccess users = mock(LiteUserAccess.class);
    private final TeamExecutionService service = mock(TeamExecutionService.class);
    private final TeamConsultationService consultation = mock(TeamConsultationService.class);
    @SuppressWarnings("unchecked")
    private final ObjectProvider<TeamExecutionService> provider = mock(ObjectProvider.class);
    @SuppressWarnings("unchecked")
    private final ObjectProvider<TeamConsultationService> consultationProvider = mock(ObjectProvider.class);
    private final UsernamePasswordAuthenticationToken auth = new UsernamePasswordAuthenticationToken(2L, null, List.of());
    private MockMvc mvc;

    @BeforeEach void setup() {
        when(provider.getIfAvailable()).thenReturn(service);
        when(consultationProvider.getIfAvailable()).thenReturn(consultation);
        when(queries.cancellationTarget("s", "w", auth)).thenReturn(
                new TeamExecutionQueries.CancellationTarget("t", ExecutionPlan.SINGLE_MODEL, 0));
        var user = new User(); user.setId(2L); when(users.requireActive(auth)).thenReturn(user);
        when(queries.work("s", "w", auth)).thenReturn(new TeamExecutionViews.Work("w", "s", "t", ExecutionState.FINISHED,
                ExecutionOutcome.UNKNOWN, "9007199254740993", "r", "1", "100", "0", null, null));
        mvc = MockMvcBuilders.standaloneSetup(new TeamExecutionController(queries, users, provider, consultationProvider))
                .setControllerAdvice(new com.easyshell.server.common.exception.GlobalExceptionHandler(), new TeamExecutionApiErrors())
                .setMessageConverters(new MappingJackson2HttpMessageConverter(new ObjectMapper().findAndRegisterModules())).build();
    }

    @Test void routesPreserveStringRevisionsAndReadUnknownWithoutRetry() throws Exception {
        mvc.perform(get("/api/v1/ai/team/sessions/s/work-items/w").principal(auth))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.revision").value("9007199254740993"))
                .andExpect(jsonPath("$.data.outcome").value("UNKNOWN")).andExpect(jsonPath("$.data.scopeSnapshotJson").doesNotExist());
        verifyNoInteractions(service);
    }

    @Test void numericRevisionAndForgedActorAreRejectedByActualMvcDeserialization() throws Exception {
        for (String body : List.of("{\"expectedRevision\":1}", "{\"expectedRevision\":\"1\",\"initiatorUserId\":1}", "{bad-json")) {
            mvc.perform(post("/api/v1/ai/team/sessions/s/work-items/w/cancel").principal(auth)
                    .contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().isBadRequest())
                    .andExpect(header().string("Cache-Control", "no-store"))
                    .andExpect(jsonPath("$.data.error.reason").value("INVALID_REQUEST"))
                    .andExpect(jsonPath("$.data.error.retryable").value(false));
        }
        verifyNoInteractions(service);
    }

    @Test void cancellationUsesActualAuthenticatedBNotInitiatorA() throws Exception {
        mvc.perform(post("/api/v1/ai/team/sessions/s/work-items/w/cancel").principal(auth)
                .contentType(MediaType.APPLICATION_JSON).content("{\"expectedRevision\":\"9007199254740993\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.revision").isString());
        verify(service).expireOrCancel(argThat(c -> c.expectedWorkRevision() == 9007199254740993L
                && c.authority() instanceof UserCancellation u && u.initiator().userId().equals("2")));
    }

    @Test void consultationCancellationUsesPersistedGenerationAndActualActor() throws Exception {
        when(queries.cancellationTarget("s", "w", auth)).thenReturn(
                new TeamExecutionQueries.CancellationTarget("t", ExecutionPlan.ONE_ROUND_TWO_EXPERTS, 7));
        mvc.perform(post("/api/v1/ai/team/sessions/s/work-items/w/cancel").principal(auth)
                .contentType(MediaType.APPLICATION_JSON).content("{\"expectedRevision\":\"3\"}"))
                .andExpect(status().isOk());
        verify(consultation).cancelTree(argThat(c -> c.expectedRootRevision() == 3
                && c.expectedRootGeneration() == 7 && c.authority().initiator().userId().equals("2")));
        verifyNoInteractions(service);
    }

    @Test void allNestedReadRoutesDelegateCompletePath() throws Exception {
        mvc.perform(get("/api/v1/ai/team/sessions/s/work-items/w/runs/r").principal(auth)).andExpect(status().isOk());
        mvc.perform(get("/api/v1/ai/team/sessions/s/work-items/w/runs/r/calls/c").principal(auth)).andExpect(status().isOk());
        mvc.perform(get("/api/v1/ai/team/sessions/s/work-items").param("limit", "2").param("topicId", "t").principal(auth)).andExpect(status().isOk());
        verify(queries).run("s", "w", "r", auth);
        verify(queries).call("s", "w", "r", "c", auth);
        verify(queries).works("s", "t", 2, null, auth);
    }

    @Test void malformedLimitUsesExecutionAdviceBeforeGlobalCatchAll() throws Exception {
        mvc.perform(get("/api/v1/ai/team/sessions/s/work-items").principal(auth).param("limit", "abc"))
                .andExpect(status().isBadRequest()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.data.error.reason").value("INVALID_REQUEST"));
    }

    @Test void dependencyFailureKeeps503ReasonAndTypedNoStoreEnvelope() throws Exception {
        when(provider.getIfAvailable()).thenReturn(null);
        mvc.perform(post("/api/v1/ai/team/sessions/s/work-items/w/cancel").principal(auth)
                .contentType(MediaType.APPLICATION_JSON).content("{\"expectedRevision\":\"1\"}"))
                .andExpect(status().isServiceUnavailable()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.data.error.reason").value("EXECUTION_SERVICE_UNAVAILABLE"));
    }
}
