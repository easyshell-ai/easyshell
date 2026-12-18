package com.easyshell.server.ai.orchestrator;

import com.easyshell.server.ai.resource.ResourceScope;
import com.easyshell.server.ai.resource.ResourceType;
import com.easyshell.server.ai.service.ChatModelFactory;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.easyshell.server.ai.tool.scope.HostSelection;
import com.easyshell.server.ai.tool.scope.ScopedToolAccess;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.repository.UserRepository;
import com.easyshell.server.service.HostAclService;
import com.easyshell.server.service.HostIdentityService;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class TargetHostContextTest {
    @ParameterizedTest
    @ValueSource(strings = {"disabled", "rotated", "missing", "alias"})
    void executionChecksTheAdmittedPairsAgainBeforeModelResolutionEvenWithoutTools(String change) throws Exception {
        var user = new User();
        user.setStatus(1);
        var users = mock(UserRepository.class);
        when(users.findById(7L)).thenReturn(Optional.of(user));
        var identities = mock(HostIdentityService.class);
        var acl = new HostAclService(identities, users);
        var ids = Set.of("a", "b");
        when(identities.activeGenerations(ids)).thenReturn(Map.of("a", 1L, "b", 2L));
        var admitted = acl.requireActiveGenerations(7L, ids);
        var proofs = admitted.entrySet().stream().map(entry -> new ResourceScope("ra-" + entry.getKey(),
                ResourceType.HOST, entry.getKey(), entry.getValue(), 7L, "ip",
                List.of(new ResourceScope.HostTarget(entry.getKey(), entry.getValue())))).toList();
        var context = new AiToolContext(7L, "ip", "session", new AiToolContext.Hosts(new HostSelection(proofs)));
        switch (change) {
            case "disabled" -> user.setStatus(0);
            case "rotated" -> when(identities.activeGenerations(ids)).thenReturn(Map.of("a", 1L, "b", 3L));
            case "missing" -> when(identities.activeGenerations(ids)).thenReturn(Map.of("a", 1L));
            case "alias" -> when(identities.activeGenerations(ids)).thenReturn(Map.of("a", 1L, "B", 2L));
        }

        var constructor = OrchestratorEngine.class.getDeclaredConstructors()[0];
        var models = mock(ChatModelFactory.class);
        var engine = (OrchestratorEngine) constructor.newInstance(Arrays.stream(constructor.getParameterTypes())
                .map(type -> type == HostAclService.class ? acl : type == ChatModelFactory.class ? models : mock(type))
                .toArray());
        engine.setScopedToolAccess(mock(ScopedToolAccess.class));
        var request = new OrchestratorRequest();
        request.setSessionId(context.sessionId());
        request.setUserId(context.userId());
        request.setSourceIp(context.sourceIp());
        request.setToolContext(context);
        request.setEnableTools(false);
        assertThat(engine.process(request).collectList().block(Duration.ofSeconds(5)))
                .extracting(AgentEvent::getType).containsExactly(AgentEvent.Type.SESSION, AgentEvent.Type.ERROR);
        verify(users, times(2)).findById(7L);
        verify(identities, times(user.getStatus() == 0 ? 1 : 2)).activeGenerations(ids);
        verifyNoMoreInteractions(identities);
        verifyNoInteractions(models);
    }
}
