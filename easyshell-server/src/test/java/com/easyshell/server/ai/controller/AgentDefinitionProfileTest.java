package com.easyshell.server.ai.controller;

import com.easyshell.server.ai.agent.AgentDefinitionRepository;
import com.easyshell.server.ai.model.dto.AgentDefinitionRequest;
import com.easyshell.server.common.exception.BusinessException;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class AgentDefinitionProfileTest {
    @ParameterizedTest @ValueSource(strings = {"default", "legacy-team", "workspace-final"})
    void everyProfileRejectsAllLegacyCrudBeforeRepositoryAccess(String profile) throws Exception {
        var ctor = AgentDefinitionController.class.getConstructors()[0];
        try (var context = new AnnotationConfigApplicationContext()) {
            context.getEnvironment().setActiveProfiles(profile);
            for (var type : ctor.getParameterTypes()) {
                assertNotEquals(AgentDefinitionRepository.class, type);
                context.getBeanFactory().registerSingleton(type.getName(), mock(type));
            }
            context.getBeanFactory().registerSingleton("users", mock(com.easyshell.server.security.LiteUserAccess.class));
            context.getBeanFactory().registerSingleton("audit", mock(com.easyshell.server.service.AuditLogService.class));
            context.register(AgentDefinitionController.class);
            context.refresh();
            assertRetired(context.getBean(AgentDefinitionController.class));
        }
    }

    private void assertRetired(AgentDefinitionController controller) {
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
    }
}
