package com.easyshell.server.ai.usage;

import com.easyshell.server.ai.controller.ActualUsageController;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.repository.UserRepository;
import com.easyshell.server.security.LiteUserAccess;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ActualUsageControllerTest {
    @Test void activeAccountsShareGlobalReadAndInvalidIdentitiesCannotRead() {
        var repository = mock(UserRepository.class);
        var service = mock(ActualUsageService.class);
        var controller = new ActualUsageController(service, new LiteUserAccess(repository));
        for (long id : new long[]{1, 2}) {
            var user = new User(); user.setStatus(1);
            when(repository.findById(id)).thenReturn(Optional.of(user));
            read(controller, new UsernamePasswordAuthenticationToken(id, null, List.of()));
        }
        verify(service, times(2)).read(any(), any());
        var disabled = new User(); disabled.setStatus(0);
        when(repository.findById(3L)).thenReturn(Optional.of(disabled));
        for (Authentication auth : new Authentication[]{null,
                new UsernamePasswordAuthenticationToken(3L, null, List.of()),
                new UsernamePasswordAuthenticationToken("agent", null, List.of()),
                new UsernamePasswordAuthenticationToken(1L, null)}) {
            assertThrows(BusinessException.class, () -> read(controller, auth));
        }
        verifyNoMoreInteractions(service);
    }

    private void read(ActualUsageController controller, Authentication auth) {
        controller.read(auth, Instant.parse("2026-11-01T00:00:00Z"), Instant.parse("2026-11-02T00:00:00Z"),
                ActualUsageQuery.GroupBy.DAY, null, null, null, false, 0, 20, java.util.Map.of());
    }
}
