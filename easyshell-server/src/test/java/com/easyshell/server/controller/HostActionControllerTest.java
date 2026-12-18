package com.easyshell.server.controller;

import com.easyshell.server.model.dto.HostActionRequest;
import com.easyshell.server.model.vo.HostActionVO;
import com.easyshell.server.security.ActiveUser;
import com.easyshell.server.security.CurrentUser;
import com.easyshell.server.service.HostActionService;
import org.junit.jupiter.api.Test;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.RequestParam;

import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class HostActionControllerTest {

    private final HostActionService service = mock(HostActionService.class);
    private final HostActionController controller = new HostActionController(service);
    private final ActiveUser actor = new ActiveUser(7L, "operator");

    @Test
    void bothEndpointsRequireUserRoleAndResolvedUser() throws Exception {
        for (var method : List.of(
                HostActionController.class.getMethod("request", String.class, HostActionRequest.class,
                        ActiveUser.class),
                HostActionController.class.getMethod("list", String.class, int.class, ActiveUser.class))) {
            assertThat(method.getAnnotation(PreAuthorize.class).value()).isEqualTo("hasRole('USER')");
            assertThat(java.util.Arrays.stream(method.getParameters())
                    .anyMatch(parameter -> parameter.isAnnotationPresent(CurrentUser.class))).isTrue();
        }
    }

    @Test
    void listDefaultsToTwentyAndForwardsTheActor() throws Exception {
        var defaultLimit = HostActionController.class
                .getMethod("list", String.class, int.class, ActiveUser.class)
                .getParameters()[1].getAnnotation(RequestParam.class).defaultValue();
        assertThat(defaultLimit).isEqualTo("20");

        var row = new HostActionVO("id", "a", 3, "REBOOT_HOST", "SENT", 7L, null,
                LocalDateTime.now(), null, null, null);
        when(service.list("a", 20, actor)).thenReturn(List.of(row));
        var response = controller.list("a", 20, actor);
        assertThat(response.getData()).containsExactly(row);
        verify(service).list("a", 20, actor);
    }

    @Test
    void generationMustBeAnExactJsonInteger() throws Exception {
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        for (String token : List.of("3.5", "\"3\"", "true", "9223372036854775808")) {
            var request = mapper.readValue("{\"expectedGeneration\":" + token + "}", HostActionRequest.class);
            assertThat(request.getExpectedGeneration()).isNull();
        }
        assertThat(mapper.readValue("{\"expectedGeneration\":3}", HostActionRequest.class)
                .getExpectedGeneration()).isEqualTo(3L);
    }

    @Test
    void requestForwardsTheValidatedBodyAndActor() {
        var request = new HostActionRequest();
        request.setAction("RESTART_AGENT");
        request.setExpectedGeneration(3L);
        request.setConfirm(true);
        var row = new HostActionVO("id", "a", 3, "RESTART_AGENT", "SENT", 7L, null,
                LocalDateTime.now(), null, null, null);
        when(service.request("a", request, actor)).thenReturn(row);

        assertThat(controller.request("a", request, actor).getData()).isSameAs(row);
        verify(service).request("a", request, actor);
    }
}
