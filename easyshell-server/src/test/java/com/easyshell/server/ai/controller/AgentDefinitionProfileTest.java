package com.easyshell.server.ai.controller;

import com.easyshell.server.ai.agent.AgentDefinitionRepository;
import com.easyshell.server.ai.model.dto.AgentDefinitionRequest;
import com.easyshell.server.common.exception.BusinessException;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.util.ReflectionTestUtils;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class AgentDefinitionProfileTest {
    @ParameterizedTest @ValueSource(strings = {"default", "legacy-team", "workspace-final"})
    void everyProfileRejectsAllLegacyCrudBeforeRepositoryAccess(String profile) throws Exception {
        var repository = mock(AgentDefinitionRepository.class);
        var ctor = AgentDefinitionController.class.getConstructors()[0];
        var args = new Object[ctor.getParameterCount()];
        for (int i = 0; i < args.length; i++) args[i] = ctor.getParameterTypes()[i] == AgentDefinitionRepository.class
                ? repository : mock(ctor.getParameterTypes()[i]);
        var controller = (AgentDefinitionController) ctor.newInstance(args);
        var environment = new MockEnvironment(); environment.setActiveProfiles(profile);
        ReflectionTestUtils.setField(controller, "environment", environment);
        List<org.junit.jupiter.api.function.Executable> endpoints = List.of(
                () -> controller.listAll(), () -> controller.getById(7L),
                () -> controller.create(new AgentDefinitionRequest()),
                () -> controller.update(7L, new AgentDefinitionRequest()),
                () -> controller.toggle(7L), () -> controller.delete(7L));
        for (var endpoint : endpoints) {
            var failure = assertThrows(BusinessException.class, endpoint);
            assertEquals(409, failure.getCode());
            assertEquals("LEGACY_AGENT_CRUD_RETIRED_USE_DEFAULT_SLOTS", failure.getMessage());
        }
        verifyNoInteractions(repository);
    }
}
