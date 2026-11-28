package com.easyshell.server.ai.config;

import com.easyshell.server.ai.resource.ResourceAgentService;
import com.easyshell.server.ai.resourcechat.BoundResourceChatRunner;
import com.easyshell.server.ai.resourcechat.DefaultBoundResourceChatRunner;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.ai.service.ChatModelFactory;
import com.easyshell.server.ai.tool.scope.ScopedReadToolFactory;
import com.easyshell.server.ai.tool.scope.ScopedToolAccess;
import com.easyshell.server.repository.AgentRepository;
import com.easyshell.server.repository.AgentTagRepository;
import com.easyshell.server.repository.ClusterRepository;
import com.easyshell.server.repository.TagRepository;
import com.easyshell.server.service.ClusterCustomFieldService;
import com.easyshell.server.security.LiteUserAccess;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Registers read-only infrastructure; chat admission controls entry availability. */
@Configuration(proxyBeanMethods = false)
public class BoundResourceChatConfiguration {

    @Bean
    ScopedToolAccess scopedToolAccess(LiteUserAccess users, ResourceAgentService resources) {
        return new ScopedToolAccess(users, resources::revalidateReadScope);
    }

    @Bean
    ScopedReadToolFactory scopedReadToolFactory(ScopedToolAccess access, AgentRepository hosts,
                                               AgentTagRepository hostTags, TagRepository tags,
                                               ClusterRepository clusters, ObjectMapper mapper,
                                               SensitiveDataFilter filter, ClusterCustomFieldService customFields) {
        return new ScopedReadToolFactory(access, hosts, hostTags, tags, clusters, mapper, filter, customFields);
    }

    @Bean
    BoundResourceChatRunner boundResourceChatRunner(ChatModelFactory models, ScopedReadToolFactory tools,
                                                   ScopedToolAccess access, SensitiveDataFilter filter) {
        return new DefaultBoundResourceChatRunner(models, tools, access, filter);
    }
}
