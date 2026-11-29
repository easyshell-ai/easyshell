package com.easyshell.server.ai.config;

import com.easyshell.server.ai.resource.ResourceAgentService;
import com.easyshell.server.ai.resource.ResourceScope;
import com.easyshell.server.ai.resource.ResourceType;
import com.easyshell.server.ai.resourcechat.BoundResourceChatRunner;
import com.easyshell.server.ai.resourcechat.DefaultBoundResourceChatRunner;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.ai.service.ChatModelFactory;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.easyshell.server.ai.tool.scope.ScopedReadToolFactory;
import com.easyshell.server.ai.tool.scope.ScopedToolAccess;
import com.easyshell.server.repository.AgentRepository;
import com.easyshell.server.repository.AgentTagRepository;
import com.easyshell.server.repository.ClusterRepository;
import com.easyshell.server.repository.TagRepository;
import com.easyshell.server.service.ClusterCustomFieldService;
import com.easyshell.server.security.LiteUserAccess;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class BoundResourceChatConfigurationTest {
    private final LiteUserAccess users = mock(LiteUserAccess.class);
    private final ResourceAgentService resources = mock(ResourceAgentService.class);
    private final ChatModelFactory models = mock(ChatModelFactory.class);
    private final AgentRepository hosts = mock(AgentRepository.class);
    private final AgentTagRepository hostTags = mock(AgentTagRepository.class);
    private final TagRepository tags = mock(TagRepository.class);
    private final ClusterRepository clusters = mock(ClusterRepository.class);
    private final ClusterCustomFieldService customFields = mock(ClusterCustomFieldService.class);
    private final SensitiveDataFilter filter = new SensitiveDataFilter();

    private final ApplicationContextRunner context = new ApplicationContextRunner()
            .withAllowCircularReferences(false)
            .withUserConfiguration(BoundResourceChatConfiguration.class)
            .withBean(LiteUserAccess.class, () -> users)
            .withBean(ResourceAgentService.class, () -> resources)
            .withBean(ChatModelFactory.class, () -> models)
            .withBean(AgentRepository.class, () -> hosts)
            .withBean(AgentTagRepository.class, () -> hostTags)
            .withBean(TagRepository.class, () -> tags)
            .withBean(ClusterRepository.class, () -> clusters)
            .withBean(ClusterCustomFieldService.class, () -> customFields)
            .withBean(ObjectMapper.class, ObjectMapper::new)
            .withBean(SensitiveDataFilter.class, () -> filter);

    @Test void registersUniqueInfrastructureWithSharedDependenciesWithoutStartingWork() {
        context.run(application -> {
            assertThat(application).hasNotFailed()
                    .hasSingleBean(ScopedToolAccess.class)
                    .hasSingleBean(ScopedReadToolFactory.class)
                    .hasSingleBean(BoundResourceChatRunner.class)
                    .hasSingleBean(DefaultBoundResourceChatRunner.class);
            var access = application.getBean(ScopedToolAccess.class);
            var factory = application.getBean(ScopedReadToolFactory.class);
            var runner = application.getBean(BoundResourceChatRunner.class);
            assertThat(ReflectionTestUtils.getField(factory, "access")).isSameAs(access);
            assertThat(ReflectionTestUtils.getField(factory, "hosts")).isSameAs(hosts);
            assertThat(ReflectionTestUtils.getField(factory, "hostTags")).isSameAs(hostTags);
            assertThat(ReflectionTestUtils.getField(factory, "tags")).isSameAs(tags);
            assertThat(ReflectionTestUtils.getField(factory, "clusters")).isSameAs(clusters);
            assertThat(ReflectionTestUtils.getField(runner, "models")).isSameAs(models);
            assertThat(ReflectionTestUtils.getField(runner, "tools")).isSameAs(factory);
            assertThat(ReflectionTestUtils.getField(runner, "access")).isSameAs(access);
            assertThat(ReflectionTestUtils.getField(runner, "filter")).isSameAs(filter);
            verifyNoInteractions(users, resources, models, hosts, hostTags, tags, clusters, customFields);
        });
    }

    @Test void accessRevalidatesFrozenScopeThroughProvidedResourceService() {
        var scope = new ResourceScope("resource-host", ResourceType.HOST, "h1", 3L, 7L, "ip",
                List.of(new ResourceScope.HostTarget("h1", 3L)));
        var toolContext = new AiToolContext(7L, "ip", "session", new AiToolContext.Resource(scope));
        when(resources.revalidateReadScope(scope)).thenReturn(scope);

        context.run(application -> {
            assertThat(application).hasNotFailed();
            assertThat(application.getBean(ScopedToolAccess.class).requireReadable(toolContext)).isSameAs(scope);
            verify(users).requireActive(7L);
            verify(resources).revalidateReadScope(scope);
            verifyNoInteractions(models, hosts, hostTags, tags, clusters, customFields);
        });
    }
}
